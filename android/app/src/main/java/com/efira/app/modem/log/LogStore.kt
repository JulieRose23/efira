package com.efira.app.modem.log

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.efira.app.R
import com.efira.app.modem.asn1.MessageDecoder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Storage for modem logs.
 *
 * Unsaved sessions (the last [KEPT_SESSIONS], the live one included) are written into Documents/<app>/unsaved
 * ([unsavedHome]), reachable by file managers; on Android 10 and earlier, or if Documents is refused, into the app's
 * own `Android/data/<app>/files/modem_logs/recent`. With a folder chosen, ended sessions move to its `unsaved`.
 *
 * Saved logs go into a `logs` folder and stay until deleted: in the chosen folder, else in Documents/<app> ([home]),
 * else in the app's own `modem_logs/logs`. They may sit in subfolders one level deep, matched case-insensitively like
 * the storage; none may be called [UNSAVED].
 *
 * A file being written can only move by a rename on the same storage, and a picked folder can't be written like a
 * file. So a session saved while recording stays where it is (in [home] if it began there or in its unsaved, else on
 * the app's own storage) and moves to the chosen folder or [home] when it ends.
 *
 * In [home] an app has only the files its own install made ([SharedFiles]). Sessions another install left there are out
 * of reach ([othersHidden]) until the user gives access to the folder; then they are listed and counted in ([others]).
 */
class LogStore internal constructor(
    private val context: Context,
    /**
     * Documents/<app>: saved logs when no folder is chosen, and always the unsaved sessions. Android 11+ keeps file
     * managers out of Android/data but lets an app keep its own files here. Null before Android 11.
     */
    private val home: File?,
    /** What Android lets the app see in [home]. */
    private val shared: SharedFiles = SharedFiles(context),
) {
    constructor(context: Context) : this(context, documentsHome(context))

    class Entry(
        /** File on the app's storage; null for a log in the chosen folder, read through [document]. */
        val file: File?,
        val document: Uri?,
        val saved: Boolean,
        val name: String,
        val size: Long,
        val startedAt: Long?,
        val endedAt: Long?,
        val device: String?,
        /** No records (the app died before the first write), or not a modem log. */
        val empty: Boolean = false,
        /** An anonymized copy ([AnonymousLog]). */
        val anonymous: Boolean = false,
        /** Folder among the saved logs; null for none, or not saved. */
        val folder: String? = null,
        /** Parent directory in the chosen folder; needed to move the document out. */
        internal val parent: Uri? = null,
        /** Holds raw DIAG data, which [diagFile] exports as a file of its own. */
        val diag: Boolean = false,
        /** An unsaved session of another install of the app ([LogStore.others]). */
        val others: Boolean = false,
    ) {
        val key: String get() = file?.path ?: document.toString()
    }

    private val root: File
        get() = File(externalFiles() ?: context.filesDir, "modem_logs")

    /** Cached getExternalFilesDir (it touches the disk, and [isSaved] runs per reading); null while unavailable. */
    @Volatile
    private var external: File? = null
    private fun externalFiles(): File? = external ?: context.getExternalFilesDir(null)?.also { external = it }
    private val recent: File get() = File(root, "recent")
    private val saved: File get() = File(root, LOGS)

    private val prefs get() = context.getSharedPreferences("modem_logs", Context.MODE_PRIVATE)
    private val resolver get() = context.contentResolver

    /** Parsed entries by key, valid while size and mtime are unchanged (the list redraws often). */
    private val known = HashMap<String, Triple<Long, Long, Entry>>()

    /**
     * Logs being written, by path, from [newSession] or [nextSession] until [closed] (following [saveLive]). Never
     * repacked, deleted or moved: a repack replaces the file, losing whatever the session writes afterwards, and a
     * prune may run after the next session has begun. Not under the store's lock, so a session never waits for a prune.
     */
    private val writing: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Saved logs and their folders (sorted by name, empty ones included). */
    class Listing(val entries: List<Entry>, val folders: List<String>)

    /** A folder with that name (case-insensitive) already exists. */
    class FolderTaken(val name: String) : IOException("there is a folder «$name» already")

    var shutGroups: Set<String>
        get() = prefs.getStringSet(SHUT, null)?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(SHUT, value).apply()
    var openFolders: Set<String>
        get() = prefs.getStringSet(OPEN, null)?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(OPEN, value).apply()

    var lastFolder: String?
        get() = prefs.getString(LAST, null)
        set(value) = prefs.edit().apply { if (value == null) remove(LAST) else putString(LAST, value) }.apply()

    var sortBy: String?
        get() = prefs.getString(SORT, null)
        set(value) = prefs.edit().apply { if (value == null) remove(SORT) else putString(SORT, value) }.apply()
    var sortDescending: Boolean?
        get() = if (prefs.contains(SORT_DOWN)) prefs.getBoolean(SORT_DOWN, true) else null
        set(value) = prefs.edit().apply { if (value == null) remove(SORT_DOWN) else putBoolean(SORT_DOWN, value) }.apply()

    /** Folder new logs are saved into from the start ([com.efira.app.modem.ModemMonitor.recordInto]); null: unsaved. */
    var recordFolder: String?
        get() = prefs.getString(RECORD, null)
        set(value) = prefs.edit().apply { if (value == null) remove(RECORD) else putString(RECORD, value) }.apply()

    /** The chosen folder for saved logs (they go into its `logs`); null means [home] or the app's own folder. */
    val folder: Uri? get() = prefs.getString(FOLDER, null)?.let(Uri::parse)

    @Volatile
    private var homeChecked = false
    @Volatile
    private var homeWritable = false

    /** [home] once a test write shows Android lets the app write there; null if not. Blocks on the first call. */
    private fun homeReady(): File? {
        val dir = home ?: return null
        if (!homeChecked) {
            homeWritable = runCatching {
                dir.mkdirs()
                val probe = File(dir, ".efira-probe")
                probe.writeBytes(ByteArray(0))
                val there = probe.isFile
                probe.delete()
                there && dir.isDirectory
            }.getOrDefault(false)
            homeChecked = true
        }
        return dir.takeIf { homeWritable }
    }

    /** Where finished saved logs go when no folder is chosen: [home]; null means they stay where they are. */
    private fun restHome(): File? = if (folder == null) homeReady() else null

    /** [home] if it exists, for listing and moving its logs. Not created here: a chosen folder doesn't need it. */
    private fun homeThere(): File? = home?.takeIf { it.isDirectory }

    @Volatile
    private var unsavedChecked = false

    /**
     * [home]'s [UNSAVED], where unsaved sessions are written; null if [home] isn't writable (then [recent]). Blocks on
     * the first call, which may rename an old folder first; synchronized so no session writes into it before that.
     */
    @Synchronized
    private fun unsavedHome(): File? {
        val dir = homeReady() ?: return null
        if (!unsavedChecked) {
            unsavedChecked = takeUnsaved(dir)
            if (unsavedChecked) spellUnsaved(dir)
        }
        return if (unsavedChecked) File(dir, UNSAVED) else null
    }

    /** Renames [dir]'s [UNSAVED] created with other casing ("Unsaved") through a temporary name, as [renameIn] does. */
    private fun spellUnsaved(dir: File) {
        val there = dir.listFiles { file -> file.isDirectory && file.name.equals(UNSAVED, ignoreCase = true) && file.name != UNSAVED }?.firstOrNull() ?: return
        val through = File(dir, "$UNSAVED $RENAMING")
        if (there.renameTo(through) && !through.renameTo(File(dir, UNSAVED))) through.renameTo(there)
        known.clear()
    }

    /**
     * Once: renames a folder of saved logs named "unsaved" in [dir] that predates the reservation, so they aren't pruned
     * as sessions. One that holds only sessions ([isSession]; the app's data was cleared) stays. False if the rename
     * failed (retried next time).
     */
    private fun takeUnsaved(dir: File): Boolean {
        if (prefs.getBoolean(UNSAVED_TAKEN, false)) return true
        val theirs = dir.listFiles { file -> file.isDirectory && file.name.equals(UNSAVED, ignoreCase = true) }?.firstOrNull()
        if (theirs != null && logFiles(theirs).any { !isSession(it.name) }) {
            var number = 2
            while (File(dir, "$UNSAVED ($number)").exists()) number++
            val renamed = "$UNSAVED ($number)"
            if (!theirs.renameTo(File(dir, renamed))) return false
            known.clear()
            if (lastFolder.equals(UNSAVED, ignoreCase = true)) lastFolder = renamed
        }
        // No longer a saved-logs folder: not recorded into, nor offered.
        if (recordFolder.equals(UNSAVED, ignoreCase = true)) recordFolder = null
        if (lastFolder.equals(UNSAVED, ignoreCase = true)) lastFolder = null
        prefs.edit().putBoolean(UNSAVED_TAKEN, true).apply()
        return true
    }

    /** True for the unsaved-session folders: [recent] and [home]'s [UNSAVED]. */
    private fun isUnsaved(dir: File?): Boolean =
        dir != null && (dir == recent || (home != null && dir.parentFile == home && dir.name.equals(UNSAVED, ignoreCase = true)))

    /**
     * Where unsaved sessions are, as a readable path: the chosen folder's "Documents/unsaved", else
     * "Documents/Efira/unsaved"; null for the app's own folder. Blocks on the first call.
     */
    fun unsavedName(): String? {
        folder?.let(::treePlace)?.let { return "$it/$UNSAVED" }
        return unsavedHome()?.let { "${Environment.DIRECTORY_DOCUMENTS}/${home?.name}/${it.name}" }
    }

    var homeNoticed: Boolean
        get() = prefs.getBoolean(NOTICED, false)
        set(value) = prefs.edit().putBoolean(NOTICED, value).apply()

    /**
     * Where saved logs are, as a readable path: the chosen folder's "Documents/logs" (else the provider's name), else
     * "Documents/Efira"; null for the app's own folder. Blocks on the first call.
     */
    fun folderName(): String? {
        val tree = folder ?: return restHome()?.let { "${Environment.DIRECTORY_DOCUMENTS}/${it.name}" }
        return treePlace(tree)?.let { "$it/$LOGS" }
    }

    /** The chosen folder as a readable name: its storage path ("Documents"), else the provider's name. */
    private fun treePlace(tree: Uri): String? {
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
        val place = if (':' in id) id.substringAfter(':') else id
        return place.ifEmpty { id.substringBefore(':') }
    }

    /** True when the chosen folder is [home] itself: nothing is moved into its `unsaved` then (it would loop). */
    private fun treeIsHome(tree: Uri): Boolean {
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return false
        val name = home?.name ?: return false
        return id.substringBefore(':') == "primary" && id.substringAfter(':').equals("${Environment.DIRECTORY_DOCUMENTS}/$name", ignoreCase = true)
    }

    /**
     * Sets the folder for saved logs (null: the app's own) and moves logs there, except live ones. Saved logs of the
     * former folder stay in it; its unsaved sessions come along, as nothing would delete them there. Blocking.
     */
    @Synchronized
    fun setFolder(tree: Uri?) {
        folder?.takeIf { it != tree }?.let(::unsavedBack)
        prefs.edit().apply { if (tree == null) remove(FOLDER) else putString(FOLDER, tree.toString()) }.apply()
        known.clear()
        // Unsaved sessions move too, packed first, as in a prune.
        prune()
    }

    /**
     * Creates the file for a session starting at [startedAt], unsaved or saved straight into [recordFolder]. It joins
     * [writing] before the file exists, so a prune never finds it unregistered.
     */
    fun newSession(startedAt: Long): File {
        // Recorded where it is kept when that is a plain directory: Documents/<app> for both unless a folder is chosen.
        // unsavedHome() first: it renames an old saved-logs folder called "unsaved", so nothing is recorded into it.
        val unsaved = unsavedHome()
        val into = recordFolder?.let { place(it, restHome() ?: saved) } ?: unsaved ?: recent
        into.mkdirs()
        return unique(into, stamp(startedAt)).also { writing += it.path }
    }

    /** File for the session continuing [before]: a saved log continues saved, in its folder, as [nextName]. */
    fun nextSession(before: File, startedAt: Long): File {
        if (!isSaved(before)) return newSession(startedAt)
        val place = before.parentFile ?: saved
        place.mkdirs()
        return unique(place, nextName(before.nameWithoutExtension)).also { writing += it.path }
    }

    /** Records that [file] ended for [why] as the app goes away (an update); the next log continues it ([goesOn]). */
    fun goesOnAfter(file: File, why: String) {
        prefs.edit().putString(GOES_ON, file.path).putString(GOES_ON_WHY, why).putLong(GOES_ON_AT, System.currentTimeMillis()).commit()
    }

    /** The log that a log starting at [at] continues, and why it ended. Returned once, and only within [GOES_ON_MS]. */
    fun goesOn(at: Long): Pair<File, String>? {
        val path = prefs.getString(GOES_ON, null) ?: return null
        val why = prefs.getString(GOES_ON_WHY, null).orEmpty()
        val ended = prefs.getLong(GOES_ON_AT, 0L)
        prefs.edit().remove(GOES_ON).remove(GOES_ON_WHY).remove(GOES_ON_AT).apply()
        return (File(path) to why).takeIf { at - ended in 0..GOES_ON_MS }
    }

    /** The session closed [file]: from now on it is pruned, packed and moved like any other log. */
    fun closed(file: File) {
        writing.remove(file.path)
    }

    /** Deletes the closed log of a discarded session; under the lock, so a running [prune] is not mid-way through it. */
    @Synchronized
    fun discard(file: File) {
        file.delete()
        known.remove(file.path)
        writing.remove(file.path)
    }

    /** True for the saved-log root directories: the app's [saved] and [home]. */
    private fun isRoot(dir: File?): Boolean = dir != null && (dir == saved || dir == home)

    /** True for a saved log stored as a file, in a folder or not (the live session too, once saved). */
    fun isSaved(file: File): Boolean = file.parentFile.let { !isUnsaved(it) && (isRoot(it) || isRoot(it?.parentFile)) }

    /** Folder of a saved log stored as a file; null for none. */
    fun folderOf(file: File): String? = file.parentFile?.takeIf { !isRoot(it) && !isUnsaved(it) && isRoot(it.parentFile) }?.name

    /** The root a rename can move [file] within: [home] for files there (its unsaved included), else [saved]. */
    private fun rootOf(file: File): File = home?.takeIf { file.parentFile == it || file.parentFile?.parentFile == it } ?: saved

    /** Saved logs first, then unsaved sessions; newest first in each. */
    fun list(): List<Entry> = listing().entries

    /** [list], with the folders the saved logs may be in. */
    @Synchronized
    fun listing(): Listing {
        layout()
        val out = ArrayList<Entry>()
        // Folder names by lower case; the chosen folder's spelling wins, then Documents', then the app's own.
        val names = HashMap<String, String>()
        out += documents(names)
        restHome()
        // Before [home]'s folders are read: this renames an old saved-logs folder called "unsaved".
        val unsaved = unsavedHome()
        homeThere()?.let { place ->
            for (file in logFiles(place)) out += entry(file, true, null)
            for (inner in subfoldersOf(place)) {
                val name = names.getOrPut(inner.name.lowercase()) { inner.name }
                for (file in logFiles(inner)) out += entry(file, true, name)
            }
        }
        for (place in listOfNotNull(recent, unsaved)) for (file in logFiles(place)) out += entry(file, false, null)
        for (child in others()) out += document(child, null, null, saved = false, others = true)
        for (file in logFiles(saved)) out += entry(file, true, null)
        for (place in subfolders()) {
            val name = names.getOrPut(place.name.lowercase()) { place.name }
            for (file in logFiles(place)) out += entry(file, true, name)
        }
        // Empty sessions are hidden (prune deletes them); saved logs are listed even when empty.
        out.removeAll { it.empty && !it.saved }
        known.keys.retainAll(out.map { it.key }.toSet())
        val sorted = out.sortedWith(compareByDescending<Entry> { it.saved }.thenByDescending { it.startedAt ?: it.file?.lastModified() ?: 0L })
        return Listing(sorted, names.values.sortedWith(String.CASE_INSENSITIVE_ORDER))
    }

    private fun entry(file: File, isSaved: Boolean, folder: String?): Entry {
        val length = file.length()
        val modified = file.lastModified()
        known[file.path]?.let { (l, m, entry) -> if (l == length && m == modified && entry.folder == folder) return entry }
        val opened = runCatching { LogFormat.open(file) }.getOrNull()
        val entry = Entry(
            file, null, isSaved, file.nameWithoutExtension, length,
            opened?.meta?.startedAt?.takeIf { it > 0 } ?: opened?.firstAt, opened?.lastAt, opened?.meta?.device?.ifEmpty { null },
            empty = opened == null || opened.chunks.isEmpty(),
            anonymous = opened?.meta?.anonymous == true,
            folder = folder,
            diag = opened?.diag?.isNotEmpty() == true,
        )
        known[file.path] = Triple(length, modified, entry)
        return entry
    }

    /**
     * Logs in the chosen folder's `logs` and its folders, adding folder names to [names]; none when no folder is chosen
     * or it can't be reached.
     */
    private fun documents(names: MutableMap<String, String>): List<Entry> {
        val tree = folder ?: return emptyList()
        unsavedOutOfLogs(tree)
        val out = ArrayList<Entry>()
        // Unsaved sessions, in the chosen folder's `unsaved` beside its `logs`.
        unsavedDocument(tree, create = false)?.takeUnless { treeIsHome(tree) }?.let { dir ->
            for (inner in children(tree, dir.id)) if (!inner.directory && isLog(inner.name)) out += document(inner, null, dir.uri, saved = false)
        }
        val directory = logsDirectory(tree, create = false) ?: return out
        val id = runCatching { DocumentsContract.getDocumentId(directory) }.getOrNull() ?: return out
        for (child in children(tree, id)) {
            if (child.directory) {
                val name = names.getOrPut(child.name.lowercase()) { child.name }
                for (inner in children(tree, child.id)) if (!inner.directory && isLog(inner.name)) out += document(inner, name, child.uri)
            } else if (isLog(child.name)) {
                out += document(child, null, directory)
            }
        }
        return out
    }

    private fun document(child: Child, folder: String?, parent: Uri?, saved: Boolean = true, others: Boolean = false): Entry {
        known[child.uri.toString()]?.let { (l, m, entry) -> if (l == child.size && m == child.modified && entry.folder == folder && entry.saved == saved) return entry }
        // Read in place through the provider's descriptor; only the header and chunk heads are read.
        val opened = runCatching {
            resolver.openFileDescriptor(child.uri, "r")?.let { ParcelFileDescriptor.AutoCloseInputStream(it).use { input -> LogFormat.open(input.channel) } }
        }.getOrNull()
        val entry = Entry(
            null, child.uri, saved, child.name.removeSuffix(".${LogFormat.EXTENSION}"), child.size,
            opened?.meta?.startedAt?.takeIf { it > 0 } ?: opened?.firstAt ?: child.modified.takeIf { it > 0 }, opened?.lastAt, opened?.meta?.device?.ifEmpty { null },
            anonymous = opened?.meta?.anonymous == true,
            folder = folder,
            parent = parent,
            diag = opened?.diag?.isNotEmpty() == true,
            others = others,
        )
        known[child.uri.toString()] = Triple(child.size, child.modified, entry)
        return entry
    }

    /**
     * Sessions of other installs in [home]'s unsaved: an earlier one, another build. None without access to that folder,
     * which the user gives ([othersAt]) or has given by choosing a folder it is in.
     */
    private fun others(): List<Child> {
        val place = othersIn ?: return emptyList()
        val (tree, id) = shared.granted(place) ?: return emptyList()
        val own = shared.names(place).toSet()
        return children(tree, id).filter { !it.directory && isLog(it.name) && it.name !in own }
    }

    /** Whether there are such sessions and no access to them. Blocking. */
    @Synchronized
    fun othersHidden(): Boolean = runCatching {
        val place = unsavedHome()?.takeIf { it.isDirectory } ?: return false
        shared.granted(place) == null && shared.holdsOthers(place)
    }.getOrDefault(false)

    private val othersIn: File? = home?.let { File(it, UNSAVED) }

    /** The folder to ask access to for them, and its readable path. */
    val othersAt: Uri? get() = othersIn?.let(shared::uri)
    val othersPlace: String get() = "${Environment.DIRECTORY_DOCUMENTS}/${home?.name}/$UNSAVED"

    /** Whether access to [tree] reaches them. */
    fun reachesOthers(tree: Uri): Boolean = othersIn?.let { shared.under(tree, it) } != null

    /**
     * A file to read [entry] from: the log itself on the app's storage, or a cache copy of one in the chosen folder.
     * The copy for [keep] (the open log) stays until another one opens. Blocking.
     */
    fun readable(entry: Entry, keep: File?): File {
        entry.file?.let { return it }
        val document = entry.document ?: throw IOException("no log")
        val copy = newCopy(entry.name, keep)
        try {
            (resolver.openInputStream(document) ?: throw IOException("cannot read ${entry.name}")).use { input -> copy.outputStream().use { input.copyTo(it) } }
        } catch (failure: IOException) {
            copy.parentFile?.deleteRecursively()
            throw failure
        }
        copies[copy.path] = entry
        return copy
    }

    /** The same for going through logs one after another: a copy of its own, which the next one replaces. Blocking. */
    fun copyForSweep(entry: Entry): File {
        entry.file?.let { return it }
        val document = entry.document ?: throw IOException("no log")
        dropSweepCopy()
        val copy = File(sweepPlace(), "log.${LogFormat.EXTENSION}")
        if (!sweepPlace().mkdirs()) throw IOException("cannot write into ${sweepPlace().path}")
        (resolver.openInputStream(document) ?: throw IOException("cannot read ${entry.name}")).use { input -> copy.outputStream().use { input.copyTo(it) } }
        return copy
    }

    fun dropSweepCopy() {
        sweepPlace().deleteRecursively()
    }

    private fun sweepPlace() = File(context.cacheDir, "modem_log_sweep")

    /** Logs in the chosen folder by the path of their copy from [readable]. */
    private val copies = ConcurrentHashMap<String, Entry>()

    /** The listed log [file] was read from ([readable]): itself or the document it is a copy of; null for an import. Blocking. */
    fun entryOf(file: File): Entry? = copies[file.path] ?: listing().entries.firstOrNull { it.file?.path == file.path }

    /** A place for a log made from another (a part of it, [LogCut]) before it is kept ([saveCopy]). */
    fun partFile(name: String): File = File(sharedPlace(), "${clean(name).ifEmpty { "log" }}.${LogFormat.EXTENSION}")

    class EmptyLog : IOException("the log holds no records")

    /** True when [uri] holds a modem log of the app's (of any version), by its first bytes. Blocking. */
    fun isLog(uri: Uri): Boolean = runCatching {
        (resolver.openInputStream(uri) ?: return false).use { input ->
            val start = ByteArray(LogFormat.CHECKED)
            var read = 0
            while (read < start.size) {
                val count = input.read(start, read, start.size - read)
                if (count < 0) break
                read += count
            }
            runCatching { LogFormat.check(start.copyOf(read)) }.exceptionOrNull() !is LogFormat.NotALog
        }
    }.getOrDefault(false)

    /** [imported] for one file. */
    fun imported(uri: Uri, keep: File?, reading: (Float) -> Unit = {}): File = imported(listOf(uri), keep, reading)

    /**
     * Imports logs from elsewhere ([uris]: picked files, or a file another app sent) to open, read from the app's
     * storage ([keep] as in [readable]): a modem log of the app's, told by its first bytes, copied under its own name;
     * else raw modem logs — one log's files, [RawImport] — copied aside and made a modem log, [reading] getting 0..1 as
     * that goes. Throws [LogFormat.NotALog], [LogFormat.NewerFormat], [EmptyLog], [RawImport.Refused]; while a raw log
     * is made, [InterruptedException] when the thread is interrupted. Blocking.
     */
    fun imported(uris: List<Uri>, keep: File?, reading: (Float) -> Unit = {}): File {
        if (uris.size == 1) {
            val uri = uris[0]
            val shown = displayName(uri)
            (resolver.openInputStream(uri) ?: throw IOException("cannot read ${shown ?: uri}")).use { input ->
                val start = ByteArray(LogFormat.CHECKED)
                var read = 0
                while (read < start.size) {
                    val count = input.read(start, read, start.size - read)
                    if (count < 0) break
                    read += count
                }
                val notOurs = runCatching { LogFormat.check(start.copyOf(read)) }.exceptionOrNull()
                if (notOurs !is LogFormat.NotALog) {
                    if (notOurs != null) throw notOurs
                    val name = shown?.takeIf { it.endsWith(".${LogFormat.EXTENSION}", ignoreCase = true) }?.dropLast(LogFormat.EXTENSION.length + 1) ?: shown
                    val copy = newCopy(name, keep)
                    try {
                        copy.outputStream().use { out ->
                            out.write(start, 0, read)
                            input.copyTo(out)
                        }
                        if (LogFormat.open(copy).chunks.isEmpty()) throw EmptyLog()
                    } catch (failure: IOException) {
                        copy.parentFile?.deleteRecursively()
                        throw failure
                    }
                    return copy
                }
            }
        }
        return importedRaw(uris, keep, reading)
    }

    /**
     * Raw modem logs [uris] made a modem log: each copied under its own name into a folder of its own (the converter
     * reads them several times, and its readers by path), with its time of last change where the provider tells it (a
     * log without a clock of its own ends then), then [RawImport]. The copies go when done.
     */
    private fun importedRaw(uris: List<Uri>, keep: File?, reading: (Float) -> Unit): File {
        // Told by the first bytes before anything is copied: a file picked by mistake is not copied whole.
        if (uris.none { kindOf(it).raw() }) throw LogFormat.NotALog()
        val places = File(context.cacheDir, "modem_log_raw")
        // Left by an import the app did not live to finish.
        places.listFiles().orEmpty().filter { System.currentTimeMillis() - it.lastModified() > RAW_LEFT_MS }.forEach { it.deleteRecursively() }
        var stamp = System.currentTimeMillis()
        while (File(places, stamp.toString()).exists()) stamp++
        val work = File(places, stamp.toString())
        if (!work.mkdirs()) throw IOException("cannot write into ${places.path}")
        try {
            val sizes = uris.map { size(it) ?: 0L }
            val total = sizes.sum().coerceAtLeast(1L)
            var copied = 0L
            val files = uris.mapIndexed { index, uri ->
                val shown = clean(displayName(uri).orEmpty()).ifEmpty { "log ${index + 1}" }
                var file = File(work, shown)
                var number = 2
                while (file.exists()) file = File(work, "$number $shown").also { number++ }
                (resolver.openInputStream(uri) ?: throw IOException("cannot read $shown")).use { input ->
                    file.outputStream().use { out ->
                        val piece = ByteArray(1 shl 16)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("stopped")
                            val count = input.read(piece)
                            if (count < 0) break
                            out.write(piece, 0, count)
                            copied += count
                            reading(RAW_COPY_SHARE * (copied.toFloat() / total).coerceAtMost(1f))
                        }
                    }
                }
                modified(uri)?.let { file.setLastModified(it) }
                file
            }
            val main = files.firstOrNull { RawImport.isRaw(it) && !isSidecar(it) } ?: throw LogFormat.NotALog()
            val out = newCopy(rawStem(main.name), keep)
            try {
                RawImport.convert(context, files, out) { reading(RAW_COPY_SHARE + (1 - RAW_COPY_SHARE) * it) }
                if (LogFormat.open(out).chunks.isEmpty()) throw EmptyLog()
            } catch (failure: Exception) {
                out.parentFile?.deleteRecursively()
                throw failure
            }
            return out
        } finally {
            work.deleteRecursively()
        }
    }

    /** What a picked file is, by its first 64 KB (as the converter tells it). */
    private fun kindOf(uri: Uri): efira.raw.Detect.Kind = runCatching {
        val head = (resolver.openInputStream(uri) ?: return efira.raw.Detect.Kind.UNKNOWN).use { input ->
            val bytes = ByteArray(RAW_HEAD)
            var read = 0
            while (read < bytes.size) {
                val count = input.read(bytes, read, bytes.size - read)
                if (count < 0) break
                read += count
            }
            bytes.copyOf(read)
        }
        efira.raw.Detect.of(head, size(uri) ?: head.size.toLong(), displayName(uri).orEmpty())
    }.getOrDefault(efira.raw.Detect.Kind.UNKNOWN)

    /** A .gpx or an .idx: goes with a raw log, is none. */
    private fun isSidecar(file: File): Boolean =
        runCatching { efira.raw.Detect.of(file.toPath()) }.getOrNull().let { it == efira.raw.Detect.Kind.GPX || it == efira.raw.Detect.Kind.IDX }

    /** A raw log's name without its kind: «test.log.gz» → «test», «modem.sdmraw» → «modem». */
    private fun rawStem(name: String): String {
        var stem = name.removeSuffix(".gz").removeSuffix(".GZ")
        val dot = stem.lastIndexOf('.')
        if (dot > 0) stem = stem.substring(0, dot)
        return stem
    }

    /** A picked file's size, where the provider tells it. */
    private fun size(uri: Uri): Long? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    }.getOrNull()

    /** When a picked file last changed (ms since 1970), where the provider tells it. */
    private fun modified(uri: Uri): Long? = runCatching {
        resolver.query(uri, arrayOf(Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it > 0 } else null
        }
    }.getOrNull() ?: uri.takeIf { it.scheme == "file" }?.path?.let { File(it).lastModified().takeIf { m -> m > 0 } }

    /** Display name of a picked file (messengers, Downloads… provide one); else the URI's last segment. */
    private fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    }.getOrNull()?.ifBlank { null } ?: uri.lastPathSegment?.substringAfterLast('/')

    /**
     * Cache path for a copied log: a folder of its own, so the copy keeps the log's name. Earlier copies are deleted,
     * except [keep]'s (the open log, still read as the timeline moves).
     */
    private fun newCopy(name: String?, keep: File?): File {
        val copies = File(context.cacheDir, "modem_log_open")
        copies.listFiles().orEmpty().filter { it != keep?.parentFile }.forEach { it.deleteRecursively() }
        var stamp = System.currentTimeMillis()
        while (File(copies, stamp.toString()).exists()) stamp++
        val place = File(copies, stamp.toString())
        if (!place.mkdirs()) throw IOException("cannot write into ${copies.path}")
        return File(place, clean(name.orEmpty()).ifEmpty { "log" } + ".${LogFormat.EXTENSION}")
    }

    /**
     * Saves the live session as [name] in [folder] by a rename where it is written (Documents/<app> or the app's
     * storage); writing continues into the renamed file.
     */
    @Synchronized
    fun saveLive(file: File, name: String, folder: String? = null): File {
        layout()
        val moved = move(file, place(folder, rootOf(file)), name)
        if (writing.remove(file.path)) writing += moved.path
        return moved
    }

    /**
     * True if the live log, saved now, reaches its place only when recording ends (the chosen folder, or [home] from
     * the app's storage). Blocks on the first call.
     */
    fun savedWhenEnded(file: File): Boolean = folder != null || (rootOf(file) == saved && restHome() != null)

    /** Saves an unsaved session as [name] in [folder]: in the chosen folder, else [home], else the app's storage. */
    @Synchronized
    fun save(entry: Entry, name: String, folder: String? = null) {
        layout()
        entry.document?.let { document ->
            if (entry.others) saveOthers(entry, document, name, folder) else saveDocument(entry, document, name, folder)
            return
        }
        val file = entry.file ?: return
        val moved = move(file, place(folder, rootOf(file)), name)
        moveOut(only = moved)
    }

    /** [save] for a session of another install: a copy of it becomes this one's. One still being recorded stays there. */
    private fun saveOthers(entry: Entry, document: Uri, name: String, folder: String?) {
        val copy = partFile(entry.name)
        try {
            copyIn(document, copy)
            saveCopy(copy, name, folder)
        } catch (failure: IOException) {
            copy.parentFile?.deleteRecursively()
            throw failure
        }
        if (System.currentTimeMillis() - (entry.endedAt ?: 0L) > OVER_MS) delete(entry)
    }

    private fun copyIn(document: Uri, file: File) {
        (resolver.openInputStream(document) ?: throw IOException("cannot read ${file.name}")).use { input -> file.outputStream().use { input.copyTo(it) } }
    }

    /** [save] for a session in the chosen folder's `unsaved`: moved into its `logs`, then renamed. */
    private fun saveDocument(entry: Entry, document: Uri, name: String, folder: String?) {
        val tree = this.folder ?: throw IOException("cannot reach ${entry.name}")
        val logs = logsDirectory(tree, create = true) ?: throw IOException("cannot reach ${folderName()}")
        val target = folderDocument(tree, logs, folder, create = true) ?: throw IOException("could not make $folder")
        val from = entry.parent ?: throw IOException("cannot move ${entry.name}")
        val wanted = "${clean(name).ifEmpty { entry.name }}.${LogFormat.EXTENSION}"
        val moved = moveDocument(document, from, target, wanted) ?: throw IOException("could not save ${entry.name}")
        known.remove(document.toString())
        // A provider move keeps the old name. Not renamed to the same name: the provider would append a number.
        if (displayName(moved) != wanted) DocumentsContract.renameDocument(resolver, moved, wanted)
    }

    /**
     * Writes [text] as [name].txt beside the saved logs (not listed as a log): in the chosen folder's `logs`, else
     * [home], else the app's own; numbered if taken. Returns the place as [folderName] says it. Blocking.
     */
    @Synchronized
    fun saveText(name: String, text: String): String? {
        val clean = clean(name).ifEmpty { "message" }
        val tree = folder
        if (tree != null) {
            val logs = logsDirectory(tree, create = true) ?: throw IOException("cannot reach ${folderName()}")
            // The provider numbers a taken name itself.
            val made = DocumentsContract.createDocument(resolver, logs, TEXT, "$clean.txt") ?: throw IOException("could not make $clean.txt")
            try {
                (resolver.openOutputStream(made, "w") ?: throw IOException("cannot write $clean.txt")).use { it.write(text.toByteArray()) }
            } catch (wrong: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, made) }
                throw wrong
            }
        } else {
            val place = restHome() ?: saved
            place.mkdirs()
            var target = File(place, "$clean.txt")
            var number = 2
            while (target.exists()) target = File(place, "$clean ($number).txt").also { number++ }
            try {
                target.writeText(text)
            } catch (wrong: Exception) {
                target.delete()
                throw wrong
            }
        }
        return folderName()
    }

    /** Creates the saved-logs folder [name], or reuses one in any case; returns its actual name. Blocking. */
    @Synchronized
    fun createFolder(name: String): String {
        val clean = clean(name).ifEmpty { throw IOException("a folder needs a name") }
        if (clean.equals(UNSAVED, ignoreCase = true)) throw FolderTaken(UNSAVED)
        val tree = folder
        if (tree != null) {
            val logs = logsDirectory(tree, create = true) ?: throw IOException("cannot reach ${folderName()}")
            children(tree, DocumentsContract.getDocumentId(logs)).firstOrNull { it.directory && it.name.equals(clean, ignoreCase = true) }?.let { return it.name }
            DocumentsContract.createDocument(resolver, logs, Document.MIME_TYPE_DIR, clean) ?: throw IOException("could not make $clean")
            return clean
        }
        val root = restHome() ?: saved
        subfoldersOf(root).firstOrNull { it.name.equals(clean, ignoreCase = true) }?.let { return it.name }
        if (!File(root, clean).mkdirs()) throw IOException("could not make $clean")
        return clean
    }

    /** Moves a saved log that isn't being written into [folder] (null: none), numbered if the name is taken. */
    @Synchronized
    fun moveTo(entry: Entry, folder: String?) {
        if (folder.equals(entry.folder, ignoreCase = true)) return
        entry.file?.let { file ->
            if (file.path in writing) throw IOException("${entry.name} is being recorded")
            // Within Documents if it is there; else on the app's storage, and then moved out.
            val root = home?.takeIf { file.parentFile == it || file.parentFile?.parentFile == it } ?: saved
            val moved = move(file, place(folder, root), file.nameWithoutExtension)
            // An emptied folder stays (it is a folder in its own right), unless it only waited to be moved out.
            if (root == saved && staging()) pruneFolder(file.parentFile)
            if (root == saved) moveOut(only = moved)
            return
        }
        val document = entry.document ?: return
        val tree = this.folder ?: throw IOException("cannot reach ${entry.name}")
        val logs = logsDirectory(tree, create = true) ?: throw IOException("cannot reach ${folderName()}")
        val target = folderDocument(tree, logs, folder, create = true) ?: throw IOException("could not make $folder")
        val from = entry.parent ?: throw IOException("cannot move ${entry.name}")
        moveDocument(document, from, target, "${entry.name}.${LogFormat.EXTENSION}") ?: throw IOException("could not move ${entry.name}")
        known.remove(document.toString())
    }

    /**
     * Renames folder [old] to [new] everywhere. [live], the log being written, follows if it is in it; returns where it
     * is now, or null if it didn't move. Throws [FolderTaken] if another folder has that name. Blocking.
     */
    @Synchronized
    fun renameFolder(old: String, new: String, live: File?): File? {
        val clean = clean(new).ifEmpty { throw IOException("a folder needs a name") }
        if (clean == old) return null
        if (clean.equals(UNSAVED, ignoreCase = true)) throw FolderTaken(UNSAVED)
        val tree = folder
        val logs = tree?.let { logsDirectory(it, create = false) }
        val documents = if (tree != null && logs != null) children(tree, DocumentsContract.getDocumentId(logs)).filter { it.directory } else emptyList()
        val own = subfolders() + homeThere()?.let(::subfoldersOf).orEmpty()
        // A name differing only in case is the same folder.
        val taken = (documents.map { it.name } + own.map { it.name }).firstOrNull { it.equals(clean, ignoreCase = true) && !it.equals(old, ignoreCase = true) }
        if (taken != null) throw FolderTaken(taken)
        // Recording into it continues under the new name.
        if (recordFolder.equals(old, ignoreCase = true)) recordFolder = clean
        // A case-only rename goes through a temporary name: the storage takes "Trip" for the "trip" already there.
        val caseOnly = clean.equals(old, ignoreCase = true)
        documents.firstOrNull { it.name.equals(old, ignoreCase = true) }?.let { directory ->
            val through = if (caseOnly) DocumentsContract.renameDocument(resolver, directory.uri, "$clean $RENAMING") else directory.uri
            DocumentsContract.renameDocument(resolver, through ?: directory.uri, clean) ?: throw IOException("could not rename $old")
        }
        // Documents first, then the app's own; the live log follows from whichever it is in.
        val inHome = homeThere()?.let { renameIn(it, old, clean, caseOnly, live) }
        return renameIn(saved, old, clean, caseOnly, live) ?: inHome
    }

    /** [renameFolder] within [root]; returns where [live] is now if it was in the folder. */
    private fun renameIn(root: File, old: String, clean: String, caseOnly: Boolean, live: File?): File? {
        val place = subfoldersOf(root).firstOrNull { it.name.equals(old, ignoreCase = true) } ?: return null
        if (!caseOnly) return carry(place, File(root, clean), live)
        // The directory itself is renamed, so its logs, live ones included, go with it.
        val through = File(root, "$clean $RENAMING")
        val target = File(root, clean)
        if (!place.renameTo(through) || !through.renameTo(target)) throw IOException("could not rename $old")
        for (path in writing.toList()) {
            if (File(path).parentFile != place) continue
            writing.remove(path)
            writing += File(target, File(path).name).path
        }
        known.clear()
        return live?.takeIf { it.parentFile == place }?.let { File(target, it.name) }
    }

    /**
     * Deletes folder [name] in the chosen folder, moving its logs out (numbered if a name is taken); [dropFolderFiles]
     * does the app's own storage. Blocking: logs may be copied.
     */
    @Synchronized
    fun dropFolderDocuments(name: String) {
        val tree = folder ?: return
        val logs = logsDirectory(tree, create = false) ?: return
        val directory = children(tree, DocumentsContract.getDocumentId(logs)).firstOrNull { it.directory && it.name.equals(name, ignoreCase = true) } ?: return
        for (child in children(tree, directory.id)) {
            if (child.directory || !isLog(child.name)) continue
            moveDocument(child.uri, directory.uri, logs, child.name) ?: throw IOException("could not move ${child.name}")
            known.remove(child.uri.toString())
        }
        dropEmpty(tree, directory)
    }

    /** [dropFolderDocuments] on the app's own storage; [live] as in [renameFolder]. */
    @Synchronized
    fun dropFolderFiles(name: String, live: File?): File? {
        // New logs are unsaved sessions again.
        if (recordFolder.equals(name, ignoreCase = true)) recordFolder = null
        val inHome = homeThere()?.let { root -> subfoldersOf(root).firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { carry(it, root, live) } }
        val place = subfolders().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return inHome
        val moved = carry(place, saved, live)
        moveOut()
        return moved ?: inHome
    }

    /**
     * Moves the logs in [from] into [to], skipping sessions still being closed; [live] follows and its new place is
     * returned. [from] is removed once empty.
     */
    private fun carry(from: File, to: File, live: File?): File? {
        // So that a renamed empty folder still exists.
        to.mkdirs()
        var followed: File? = null
        for (file in logFiles(from)) {
            val isLive = file == live
            if (file.path in writing && !isLive) continue
            val moved = move(file, to, file.nameWithoutExtension)
            if (isLive) {
                if (writing.remove(file.path)) writing += moved.path
                followed = moved
            }
        }
        // A case-only rename leaves the same path.
        if (from.exists() && from != to) pruneFolder(from)
        return followed
    }

    /** Deletes a saved-logs folder once it is empty, ignoring leftover repack `.part` files. */
    private fun pruneFolder(place: File?) {
        if (place == null || isRoot(place) || isUnsaved(place) || !isRoot(place.parentFile)) return
        place.listFiles { file -> file.name.endsWith(".${LogFormat.EXTENSION}.part") }.orEmpty().forEach { it.delete() }
        if (place.listFiles().isNullOrEmpty()) place.delete()
    }

    @Synchronized
    fun rename(entry: Entry, name: String) {
        val clean = clean(name).ifEmpty { entry.name }
        entry.file?.let { move(it, it.parentFile ?: saved, clean); return }
        val document = entry.document ?: return
        DocumentsContract.renameDocument(resolver, document, "$clean.${LogFormat.EXTENSION}") ?: throw IOException("could not rename ${entry.name}")
        known.remove(document.toString())
    }

    @Synchronized
    fun delete(entry: Entry): Boolean {
        known.remove(entry.key)
        entry.file?.let { return it.delete() }
        val document = entry.document ?: return false
        return runCatching { DocumentsContract.deleteDocument(resolver, document) }.getOrDefault(false)
    }

    /**
     * Deletes unsaved sessions beyond the last [KEPT_SESSIONS] (live ones count but stay) or past [KEPT_BYTES] in total.
     * Those of other installs ([others]) count too. Logs the app couldn't close (killed, the usual end on a phone) get
     * their open end packed; ended ones move into the chosen folder. Live logs are never touched ([writing]).
     */
    @Synchronized
    fun prune() {
        layout()
        val unsaved = listOfNotNull(recent, unsavedHome())
        // [home] holds many saved logs: pack only those changed since the last prune (all on a process's first prune,
        // since a process killed mid-log leaves it open).
        val since = packedUpTo - 2_000
        packedUpTo = System.currentTimeMillis()
        val inHome = homeThere()?.let { listOf(it) + subfoldersOf(it) }.orEmpty()
        for (place in unsaved + listOf(saved) + subfolders() + inHome) {
            val inside = filesIn(place)
            inside.filter { it.extension == LogFormat.EXTENSION && it.path !in writing && (place !in inHome || it.lastModified() >= since) }
                .forEach { runCatching { LogFormat.repack(it) } }
            // Leftovers of a repack killed halfway.
            inside.filter { it.name.endsWith(".${LogFormat.EXTENSION}.part") }.forEach { it.delete() }
        }
        val (live, files) = unsaved.flatMap(::logFiles).partition { it.path in writing }
        // Sessions already moved to the chosen folder's `unsaved` count too.
        val tree = folder
        tree?.let(::unsavedOutOfLogs)
        tree?.let(::unsavedSetAside)
        val away = tree?.takeUnless(::treeIsHome)?.let { unsavedDocument(it, create = false) }
            ?.let { dir -> children(tree, dir.id).filter { !it.directory && isLog(it.name) }.map { it to ended(it, dir.uri) } }.orEmpty()
        // Another build may still be writing one of these: like a live log of this one's, it counts and stays.
        val (recording, past) = others().partition { System.currentTimeMillis() - it.modified < OVER_MS }
        val sessions = files.map { file ->
            Kept(file.lastModified(), file.length(), { entry(file, false, null).empty }) {
                file.delete()
                known.remove(file.path)
            }
        } + away.map { (child, ended) ->
            Kept(ended, child.size, { false }) {
                runCatching { DocumentsContract.deleteDocument(resolver, child.uri) }
                known.remove(child.uri.toString())
            }
        } + past.map { child ->
            Kept(child.modified, child.size, { false }) { runCatching { DocumentsContract.deleteDocument(resolver, child.uri) } }
        }
        val room = KEPT_SESSIONS - live.size - recording.size
        var total = 0L
        sessions.sortedByDescending { it.ended }.forEachIndexed { index, session ->
            total += session.size
            if (index >= room || total > KEPT_BYTES || session.empty()) session.drop()
        }
        moveOut()
        moveUnsavedOut()
    }

    /** An unsaved session as [prune] weighs it: its end, size, whether it is empty; [drop] deletes it. */
    private class Kept(val ended: Long, val size: Long, val empty: () -> Boolean, val drop: () -> Unit)

    /** When the session in [child] ended: a document's own time is when it was moved there, maybe days later. */
    private fun ended(child: Child, parent: Uri): Long =
        listOfNotNull(child.modified.takeIf { it > 0 }, document(child, null, parent, saved = false).endedAt).minOrNull() ?: System.currentTimeMillis()

    /** Copies ended unsaved sessions into the chosen folder's `unsaved`, deleting each original once copied. */
    private fun moveUnsavedOut() {
        val tree = folder?.takeUnless(::treeIsHome) ?: return
        val files = listOfNotNull(recent, unsavedHome()).flatMap(::logFiles).filter { it.path !in writing }
        if (files.isEmpty()) return
        val into = unsavedDocument(tree, create = true) ?: return
        for (file in files) copyOut(file, into.uri)
    }

    /** Brings the sessions in [tree]'s `unsaved` back to where they are written, before [tree] goes out of reach. */
    private fun unsavedBack(tree: Uri) {
        if (treeIsHome(tree)) return
        val dir = unsavedDocument(tree, create = false) ?: return
        val into = (unsavedHome() ?: recent).apply { mkdirs() }
        for (child in children(tree, dir.id)) {
            if (child.directory || !isLog(child.name)) continue
            val ended = ended(child, dir.uri)
            val file = unique(into, child.name.removeSuffix(".${LogFormat.EXTENSION}"))
            if (runCatching { copyIn(child.uri, file) }.isFailure) {
                file.delete()
                continue
            }
            file.setLastModified(ended)
            runCatching { DocumentsContract.deleteDocument(resolver, child.uri) }
        }
        dropEmpty(tree, dir)
    }

    /**
     * The chosen folder's `unsaved`, created if [create]. On first use, an existing `unsaved` with logs a person named
     * predates the reservation and becomes "unsaved (2)", as in [takeUnsaved]. Null if absent or unreachable.
     */
    private fun unsavedDocument(tree: Uri, create: Boolean): Child? {
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
        val inRoot = children(tree, rootId)
        var found = inRoot.firstOrNull { it.directory && it.name.equals(UNSAVED, ignoreCase = true) }
        if (prefs.getString(UNSAVED_ROOT, null) != tree.toString()) {
            if (found != null && children(tree, found.id).any { !it.directory && isLog(it.name) && !isSession(it.name) }) {
                val taken = inRoot.map { it.name.lowercase() }.toSet()
                var number = 2
                while ("$UNSAVED ($number)" in taken) number++
                runCatching { DocumentsContract.renameDocument(resolver, found.uri, "$UNSAVED ($number)") }.getOrNull() ?: return null
                known.clear()
                found = null
            }
            prefs.edit().putString(UNSAVED_ROOT, tree.toString()).apply()
        }
        if (found != null || !create) return found
        val root = runCatching { DocumentsContract.buildDocumentUriUsingTree(tree, rootId) }.getOrNull() ?: return null
        val made = runCatching { DocumentsContract.createDocument(resolver, root, Document.MIME_TYPE_DIR, UNSAVED) }.getOrNull() ?: return null
        return Child(made, DocumentsContract.getDocumentId(made), UNSAVED, true, 0L, 0L)
    }

    /**
     * Moves sessions into [tree]'s `unsaved` from the "unsaved (2)" beside it, where an older version put any it found
     * there on first use: an earlier install's, another build's, its own before a change of folder. A folder with
     * anything else in it is a person's.
     */
    private fun unsavedSetAside(tree: Uri) {
        if (treeIsHome(tree)) return
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return
        for (old in children(tree, rootId)) {
            if (!old.directory || !SET_ASIDE.matches(old.name)) continue
            val sessions = children(tree, old.id)
            if (sessions.isEmpty() || sessions.any { it.directory || !isSession(it.name) }) continue
            val into = unsavedDocument(tree, create = true) ?: return
            for (child in sessions) moveDocument(child.uri, old.uri, into.uri, child.name) ?: return
            dropEmpty(tree, old)
        }
    }

    /** Moves sessions an older version put in the chosen folder's `logs/unsaved` into `unsaved`; retried until done. */
    private fun unsavedOutOfLogs(tree: Uri) {
        if (prefs.getString(UNSAVED_TREE, null) != tree.toString()) return
        val logs = logsDirectory(tree, create = false)
        val logsId = logs?.let { runCatching { DocumentsContract.getDocumentId(it) }.getOrNull() }
        val old = logsId?.let { id -> children(tree, id).firstOrNull { it.directory && it.name.equals(UNSAVED, ignoreCase = true) } }
        if (old != null) {
            val sessions = children(tree, old.id).filter { !it.directory && isLog(it.name) }
            if (sessions.isNotEmpty()) {
                val into = unsavedDocument(tree, create = true) ?: return
                for (child in sessions) {
                    moveDocument(child.uri, old.uri, into.uri, child.name) ?: return
                    known.remove(child.uri.toString())
                }
            }
            dropEmpty(tree, old)
        }
        prefs.edit().remove(UNSAVED_TREE).apply()
    }

    /** When [prune] last packed [home]'s logs; those changed since are packed next time. */
    private var packedUpTo = 0L

    /** A content URI other apps can read the log through (sharing, keeping elsewhere). */
    fun shareUri(entry: Entry): Uri = entry.document ?: FileProvider.getUriForFile(context, context.packageName + ".files", entry.file!!)

    /** The same for a file made by [anonymous]. */
    fun shareUri(file: File): Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)

    /**
     * Makes [entry]'s anonymized copy ([AnonymousLog]) in a folder of its own, to share or keep ([saveCopy]). A log in
     * the chosen folder or still being written ([live]) is copied first. Blocking; [progress] 0…1 may throw to cancel.
     */
    fun anonymous(entry: Entry, live: Boolean, keep: File?, decoder: MessageDecoder, progress: (Float) -> Unit): File {
        val place = sharedPlace()
        val still = File(place, "source.${LogFormat.EXTENSION}")
        try {
            val source = readable(entry, keep)
            if (live) source.copyTo(still)
            val target = File(place, "$ANONYMOUS.${LogFormat.EXTENSION}")
            AnonymousLog.make(if (live) still else source, target, decoder, progress = progress)
            return target
        } catch (failure: Throwable) {
            place.deleteRecursively()
            throw failure
        } finally {
            still.delete()
        }
    }

    /** Runs [read] on a channel over [entry]'s file (through the provider's descriptor for a document). Blocking. */
    private fun <T> channel(entry: Entry, read: (java.nio.channels.FileChannel) -> T): T {
        entry.file?.let { file -> return java.io.RandomAccessFile(file, "r").use { read(it.channel) } }
        val document = entry.document ?: throw IOException("no log")
        return (resolver.openFileDescriptor(document, "r") ?: throw IOException("cannot read ${entry.name}")).use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).channel.use(read)
        }
    }

    /**
     * Export extension of [entry]'s raw DIAG ([DiagExport]); null if none. Blocking the first time per log: it unpacks
     * the first DIAG chunk.
     */
    fun diagExtension(entry: Entry): String? {
        if (!entry.diag) return null
        diagKinds[entry.key]?.let { return it.ifEmpty { null } }
        val extension = channel(entry) { DiagExport.extension(it) }
        diagKinds[entry.key] = extension.orEmpty()
        return extension
    }

    /** [diagExtension]'s cached answer for [entry]; null if not read yet, or none. */
    fun knownDiagExtension(entry: Entry): String? = diagKinds[entry.key]?.ifEmpty { null }

    fun diagRead(entry: Entry): Boolean = diagKinds.containsKey(entry.key)

    /** [diagExtension] results by [Entry.key], "" for none. Safe to cache: a log's first DIAG chunk never changes. */
    private val diagKinds = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Exports [entry]'s raw DIAG as a file other tools read ([DiagExport]), in a folder like [anonymous]'s. Blocking;
     * [progress] 0…1 may throw to cancel.
     */
    fun diagFile(entry: Entry, progress: (Float) -> Unit): File {
        val place = sharedPlace()
        try {
            return channel(entry) { source ->
                val opened = LogFormat.open(source)
                val extension = DiagExport.extension(source, opened) ?: throw IOException("no raw DIAG in ${entry.name}")
                val target = File(place, "${clean(entry.name).ifEmpty { "log" }}.$extension")
                target.outputStream().use { DiagExport.write(source, it, opened, progress) }
                target
            }
        } catch (failure: Throwable) {
            place.deleteRecursively()
            throw failure
        }
    }

    /** A new folder for a file to share. Older ones go after a day (a raw DIAG file may be hundreds of MB). */
    private fun sharedPlace(): File {
        val shared = File(root, SHARED)
        val now = System.currentTimeMillis()
        shared.listFiles().orEmpty().filter { now - it.lastModified() > 86_400_000L }.forEach { it.deleteRecursively() }
        var stamp = now
        while (File(shared, stamp.toString()).exists()) stamp++
        val place = File(shared, stamp.toString())
        if (!place.mkdirs()) throw IOException("cannot write into ${shared.path}")
        return place
    }

    /** Keeps a copy made by [anonymous] among the saved logs as [name], in [folder] (the source log's). */
    @Synchronized
    fun saveCopy(file: File, name: String, folder: String? = null) {
        layout()
        val moved = move(file, place(folder), name)
        file.parentFile?.delete()
        moveOut(only = moved)
    }

    /** A log with unreadable places stays: its part lacks them, or can't be told to lack nothing. */
    class NotWhole : IOException("the log has places that can't be read")

    /**
     * Puts [part], made from [entry]'s log with [gaps], in its place, under its name. The log goes only once the part is
     * whole beside it; on any failure before that it stays as it was. False if the log can't be deleted: the part then
     * stays beside it, numbered. Throws [NotWhole]. Blocking.
     */
    @Synchronized
    fun replace(entry: Entry, part: File, gaps: LogCut.Gaps): Boolean {
        if (!gaps.replaceable) throw NotWhole()
        val file = entry.file ?: return replaceDocument(entry, part)
        if (file.path in writing) throw IOException("${entry.name} is being recorded")
        val size = part.length()
        // A name [prune] sweeps if the app is killed halfway, as in [LogFormat.repack].
        val aside = File(file.parentFile, file.name + ".part")
        try {
            if (!part.renameTo(aside)) {
                part.inputStream().use { input ->
                    aside.outputStream().use { out ->
                        input.copyTo(out)
                        out.fd.sync()
                    }
                }
            }
            if (size == 0L || aside.length() != size) throw IOException("could not write ${file.name}")
            Files.move(aside.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            aside.delete()
        }
        known.remove(file.path)
        dropPart(part)
        return true
    }

    /** [replace] in the chosen folder, where nothing is replaced in one step: the part is written, read back, renamed. */
    private fun replaceDocument(entry: Entry, part: File): Boolean {
        val document = entry.document ?: throw IOException("no log")
        val into = entry.parent ?: throw IOException("cannot reach ${entry.name}")
        val made = DocumentsContract.createDocument(resolver, into, MIME, "${nextName(entry.name)}.${LogFormat.EXTENSION}") ?: throw IOException("could not write ${entry.name}")
        try {
            (resolver.openOutputStream(made, "w") ?: throw IOException("cannot write ${entry.name}")).use { out -> part.inputStream().use { it.copyTo(out) } }
            val there = (resolver.openInputStream(made) ?: throw IOException("cannot read ${entry.name}")).use(::checksum)
            if (there != part.inputStream().use(::checksum)) throw IOException("could not write ${entry.name}")
        } catch (failure: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, made) }
            throw failure
        }
        dropPart(part)
        if (!delete(entry)) return false
        runCatching { DocumentsContract.renameDocument(resolver, made, "${entry.name}.${LogFormat.EXTENSION}") }
        return true
    }

    /** CRC and length. */
    private fun checksum(input: java.io.InputStream): Pair<Long, Long> {
        val crc = java.util.zip.CRC32()
        val step = ByteArray(64 * 1024)
        var length = 0L
        while (true) {
            val read = input.read(step)
            if (read < 0) return crc.value to length
            crc.update(step, 0, read)
            length += read
        }
    }

    /** Deletes a file made in [partFile]'s place, and the place. */
    fun dropPart(part: File) {
        part.delete()
        part.parentFile?.delete()
    }

    fun defaultName(entry: Entry): String = entry.startedAt?.let(::stamp) ?: entry.name

    /** Moves saved logs from the old `saved/` into `logs/`, once. */
    private fun layout() {
        val old = File(root, "saved")
        if (!old.isDirectory) return
        saved.mkdirs()
        old.listFiles { file -> file.isFile && file.extension == LogFormat.EXTENSION }.orEmpty().forEach { it.renameTo(unique(saved, it.nameWithoutExtension)) }
        if (old.listFiles().isNullOrEmpty()) old.delete()
    }

    /**
     * Moves saved logs from the app's storage into the chosen folder's `logs` (just [only] if given), keeping their
     * folders; live logs and failed copies stay. Emptied app folders are recreated there, then deleted.
     */
    private fun moveOut(only: File? = null) {
        val tree = folder ?: return moveHome(only)
        // Logs in Documents move too: the chosen folder replaces Documents for all of them.
        val documents = homeThere()?.let { listOf(it) + subfoldersOf(it) }.orEmpty()
        val files = (only?.let { listOf(it) } ?: (listOf(saved) + subfolders() + documents).flatMap(::logFiles))
            .filter { it.path !in writing }
        val emptied = (only?.parentFile?.let(::listOf) ?: (subfolders() + documents)).filter { !isRoot(it) && isRoot(it.parentFile) }
        if (files.isEmpty() && emptied.none { logFiles(it).isEmpty() }) return
        val directory = logsDirectory(tree, create = true) ?: return
        val targets = HashMap<String?, Uri?>()
        fun target(name: String?) = targets.getOrPut(name?.lowercase()) { runCatching { folderDocument(tree, directory, name, create = true) }.getOrNull() }
        for (file in files) copyOut(file, target(folderOf(file)) ?: continue)
        for (place in emptied) {
            if (logFiles(place).isNotEmpty() || target(place.name) == null) continue
            pruneFolder(place)
        }
    }

    /** Copies [file] into the chosen folder's directory [into] under its name, then deletes it; kept on failure. */
    private fun copyOut(file: File, into: Uri) {
        val made = runCatching { DocumentsContract.createDocument(resolver, into, MIME, file.name) }.getOrNull() ?: return
        val copied = runCatching {
            (resolver.openOutputStream(made, "w") ?: throw IOException("cannot write")).use { out -> file.inputStream().use { it.copyTo(out) } }
        }.isSuccess
        if (copied) {
            file.delete()
            known.remove(file.path)
        } else {
            runCatching { DocumentsContract.deleteDocument(resolver, made) }
        }
    }

    /** [moveOut] into [home] while no folder is chosen: renamed where possible, else copied and deleted. */
    private fun moveHome(only: File?) {
        val rest = restHome() ?: return
        val files = (only?.let { listOf(it) } ?: (listOf(saved) + subfolders()).flatMap(::logFiles))
            .filter { it.path !in writing && (it.parentFile == saved || it.parentFile?.parentFile == saved) }
        val emptied = (only?.parentFile?.let(::listOf) ?: subfolders()).filter { it != saved && it.parentFile == saved }
        for (file in files) {
            val into = place(folderOf(file), rest)
            into.mkdirs()
            val target = unique(into, file.nameWithoutExtension)
            val moved = file.renameTo(target) || runCatching {
                file.copyTo(target)
                file.delete()
            }.getOrElse {
                target.delete()
                false
            }
            if (moved) known.remove(file.path)
        }
        for (place in emptied) {
            if (logFiles(place).isNotEmpty()) continue
            place(place.name, rest).mkdirs()
            pruneFolder(place)
        }
    }

    /** True when saved logs on the app's storage only wait there to be moved out (to a chosen folder or [home]). */
    private fun staging(): Boolean = folder != null || restHome() != null

    /** Directory under [root] for [folder] (null: [root]); reuses an existing folder in any case. */
    private fun place(folder: String?, root: File = saved): File {
        val name = folder?.let(::clean)?.ifEmpty { null } ?: return root
        return subfoldersOf(root).firstOrNull { it.name.equals(name, ignoreCase = true) } ?: File(root, name)
    }

    private fun subfolders(): List<File> = subfoldersOf(saved)

    /** [root]'s saved-log folders (in [home], all but its unsaved and the hidden one of [SharedFiles.holdsOthers]). */
    private fun subfoldersOf(root: File): List<File> = root.listFiles { file -> file.isDirectory && !isUnsaved(file) && !file.name.startsWith('.') }.orEmpty().toList()

    /** The app's files in [place]. */
    private fun filesIn(place: File): List<File> {
        val names = if (home != null && (place == home || place.parentFile == home)) shared.names(place) else place.list().orEmpty().asList()
        return names.map { File(place, it) }.filter { it.isFile }
    }

    private fun logFiles(place: File): List<File> = filesIn(place).filter { it.extension == LogFormat.EXTENSION }

    private fun isLog(name: String) = name.endsWith(".${LogFormat.EXTENSION}")

    /** [folder] inside the chosen folder's [logs] (null: [logs]), in any case; created if missing when [create]. */
    private fun folderDocument(tree: Uri, logs: Uri, folder: String?, create: Boolean): Uri? {
        val name = folder?.let(::clean)?.ifEmpty { null } ?: return logs
        children(tree, DocumentsContract.getDocumentId(logs)).firstOrNull { it.directory && it.name.equals(name, ignoreCase = true) }?.let { return it.uri }
        return if (create) DocumentsContract.createDocument(resolver, logs, Document.MIME_TYPE_DIR, name) else null
    }

    /** Moves [document] to [to], or copies it as [name] and deletes it; returns the new URI, null on failure. */
    private fun moveDocument(document: Uri, from: Uri, to: Uri, name: String): Uri? {
        runCatching { DocumentsContract.moveDocument(resolver, document, from, to) }.getOrNull()?.let { return it }
        val target = runCatching { DocumentsContract.createDocument(resolver, to, MIME, name) }.getOrNull() ?: return null
        val copied = runCatching {
            (resolver.openOutputStream(target, "w") ?: throw IOException("cannot write")).use { out ->
                (resolver.openInputStream(document) ?: throw IOException("cannot read $name")).use { it.copyTo(out) }
            }
        }.isSuccess
        if (!copied) {
            runCatching { DocumentsContract.deleteDocument(resolver, target) }
            return null
        }
        runCatching { DocumentsContract.deleteDocument(resolver, document) }
        return target
    }

    private class Child(val uri: Uri, val id: String, val name: String, val directory: Boolean, val size: Long, val modified: Long)

    /** The chosen folder's `logs` directory, created if missing when [create]; null if the folder can't be reached. */
    private fun logsDirectory(tree: Uri, create: Boolean): Uri? = runCatching {
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        children(tree, treeId).firstOrNull { it.directory && it.name == LOGS }?.uri
            ?: if (create) DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, treeId), Document.MIME_TYPE_DIR, LOGS) else null
    }.getOrNull()

    private fun children(tree: Uri, parentId: String): List<Child> {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val out = ArrayList<Child>()
        runCatching {
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId), columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    out += Child(
                        DocumentsContract.buildDocumentUriUsingTree(tree, id),
                        id,
                        cursor.getString(1).orEmpty(),
                        cursor.getString(2) == Document.MIME_TYPE_DIR,
                        if (cursor.isNull(3)) 0L else cursor.getLong(3),
                        if (cursor.isNull(4)) 0L else cursor.getLong(4),
                    )
                }
            }
        }
        return out
    }

    /** Deletes [directory] if it is known to be empty: whatever is in a directory goes with it. */
    private fun dropEmpty(tree: Uri, directory: Child) {
        val inside = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directory.id)
        runCatching {
            val empty = resolver.query(inside, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.count == 0 }
            if (empty == true) DocumentsContract.deleteDocument(resolver, directory.uri)
        }
    }

    private fun move(file: File, folder: File, name: String): File {
        folder.mkdirs()
        val clean = clean(name).ifEmpty { file.nameWithoutExtension }
        if (file.parentFile == folder && file.nameWithoutExtension == clean) return file
        val target = unique(folder, clean)
        if (!file.renameTo(target)) throw IOException("could not move ${file.name}")
        known.remove(file.path)
        return target
    }

    private fun unique(folder: File, name: String): File {
        var target = File(folder, "$name.${LogFormat.EXTENSION}")
        var number = 2
        while (target.exists()) target = File(folder, "$name ($number).${LogFormat.EXTENSION}").also { number++ }
        return target
    }

    companion object {
        /** The bar's share of copying a raw log aside, before it is made a log. */
        private const val RAW_COPY_SHARE = 0.1f

        /** A raw log's first bytes read to tell its kind (the converter's own look: efira.raw.Detect). */
        private const val RAW_HEAD = 64 shl 10

        /** A raw import's folder this old is left over from an app gone meanwhile. */
        private const val RAW_LEFT_MS = 3_600_000L

        /** Most unsaved sessions kept, the live one included. */
        const val KEPT_SESSIONS = 3
        private const val KEPT_BYTES = 2L * 1024 * 1024 * 1024
        /** A log with nothing new for this long has ended: after such a pause the app begins another. */
        private const val OVER_MS = 30 * 60_000L
        private const val FOLDER = "folder"
        private const val SHUT = "shut_groups"
        private const val OPEN = "open_folders"
        private const val LAST = "last_folder"
        private const val SORT = "sort_by"
        private const val SORT_DOWN = "sort_descending"
        private const val RECORD = "record_folder"
        private const val NOTICED = "home_noticed"
        private const val UNSAVED_TAKEN = "unsaved_taken"
        /** Chosen folder whose `logs/unsaved` an older version used for sessions ([unsavedOutOfLogs]). */
        private const val UNSAVED_TREE = "unsaved_tree"
        /** Chosen folder whose `unsaved` is already claimed for sessions ([unsavedDocument]). */
        private const val UNSAVED_ROOT = "unsaved_root"
        /** [goesOnAfter]: the log that ended, why, and when. */
        private const val GOES_ON = "goes_on_from"
        private const val GOES_ON_WHY = "goes_on_why"
        private const val GOES_ON_AT = "goes_on_at"
        /** How long after a restart-ended log the next one still continues it (an update takes seconds). */
        private const val GOES_ON_MS = 10 * 60_000L

        /** Folder name for unsaved sessions in Documents/<app> and beside a chosen folder's `logs`; reserved. */
        const val UNSAVED = "unsaved"

        /** Appended to a folder's name briefly during a case-only rename. */
        private const val RENAMING = "(renaming)"

        private val SET_ASIDE = Regex("$UNSAVED \\(\\d+\\)", RegexOption.IGNORE_CASE)
        private val SESSION = Regex("""\d{4}-\d\d-\d\d \d\d-\d\d-\d\d( \(\d+\))*\.${LogFormat.EXTENSION}""")
        private const val LOGS = "logs"
        private const val SHARED = "shared"

        private const val ANONYMOUS = "Anonymous log"
        private const val MIME = "application/octet-stream"
        private const val TEXT = "text/plain"

        fun stamp(at: Long): String = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date(at))

        /** Whether a file is named as sessions are ([stamp], numbered if taken): nobody gave it a name. */
        internal fun isSession(file: String): Boolean = SESSION.matches(file)

        /** Name for the log continuing [name]: "Trip" → "Trip (2)" → "Trip (3)". */
        fun nextName(name: String): String {
            val numbered = Regex("(.+) \\((\\d{1,2})\\)").matchEntire(name) ?: return "$name (2)"
            return "${numbered.groupValues[1]} (${numbered.groupValues[2].toInt() + 1})"
        }

        /** Documents/<app> on Android 11+, for saved and unsaved logs; null before. */
        private fun documentsHome(context: Context): File? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching { File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), context.getString(R.string.modem_log_home_folder)) }.getOrNull()
            else null

        /** A name a file can carry: no slashes or control characters, not too long. */
        fun clean(name: String): String = name.filter { it >= ' ' && it !in "/\\:*?\"<>|" }.trim().trim('.').take(80)
    }
}
