package com.efira.app.modem.qc

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One backup zip of the modem's partitions: name, size, time and location. */
class PartitionBackup(val name: String, val size: Long, val modified: Long, val uri: Uri?, val file: File?) {
    /** Made on a phone of this model, by the name: the folder may hold other phones' backups too. */
    val ofThisModel: Boolean get() = name.startsWith(PREFIX)
}

/** Whose partitions a backup copies. */
enum class BackupKind { QUALCOMM, SHANNON, MEDIATEK }

/** Every backup made here is named this plus its time. */
private val PREFIX = "modem_partitions_${Build.MODEL.replace(Regex("[^A-Za-z0-9]+"), "-")}_"

/**
 * Read-only backups of the modem's own partitions (root): one zip each with the images, manifest.json (sizes and
 * SHA-256) and README.txt on restoring by hand, under `backups` in the log folder ([folder], else the app's own
 * modem_logs). Qualcomm: modemst1 and modemst2 (the two live EFS copies), fsg (the golden copy) and fsc, everything
 * the modem keeps including IMEI and calibration; 25 MB raw, ~7.5 MB zipped on an X52 (encrypted, only empty
 * space compresses). Shannon (Pixel): efs (NV files, IMEI, calibration), efs_backup, modem_userdata and persist, f2fs
 * file systems the phone keeps mounted; 320 MB raw, ~2.5 MB zipped on an Exynos 5400. MediaTek: nvdata (the modem's
 * NVRAM files), nvcfg, protect1 and protect2 (IMEI and other protected records), mounted ext4 file systems, and nvram
 * (the raw copy calibration is restored from).
 */
class PartitionBackups(private val context: Context, private val scope: CoroutineScope, private val folder: () -> Uri?) {
    private val resolver get() = context.contentResolver
    private val own: File get() = File(File(context.getExternalFilesDir(null) ?: context.filesDir, "modem_logs"), BACKUPS)

    /**
     * [found]: the folder's backups, newest first; null until read. [part]: the partition being read while a backup is
     * made ("" before the first), else null. [error]: why the last one failed.
     */
    data class State(val found: List<PartitionBackup>? = null, val part: String? = null, val error: String? = null) {
        val making: Boolean get() = part != null

        /** The newest backup of this phone's model. */
        val newest: PartitionBackup? get() = found?.firstOrNull { it.ofThisModel }
    }

    private val current = MutableStateFlow(State())
    val state: StateFlow<State> get() = current

    /** Reads the folder again (it may have changed outside the app) and forgets an earlier failure. */
    fun refresh() {
        scope.launch(Dispatchers.IO) { reread { it.copy(error = null) } }
    }

    /** Makes a backup in [scope], so it outlives the UI that asked; does nothing while one is being made. */
    fun make(kind: BackupKind = BackupKind.QUALCOMM) {
        if (current.getAndUpdate { if (it.making) it else it.copy(part = "", error = null) }.making) return
        scope.launch(Dispatchers.IO) {
            val failure = runCatching { take(kind) { part -> current.update { it.copy(part = part) } } }.exceptionOrNull()
            reread { state -> state.copy(part = null, error = failure?.let { it.message ?: it.javaClass.simpleName }) }
        }
    }

    /**
     * Writes zip [name] into the same folder through [fill] (off the main thread): another kind of backup, listed with
     * these once written. One cut short or cancelled is removed.
     */
    suspend fun writeZip(name: String, fill: suspend (ZipOutputStream) -> Unit) {
        val (out, backup) = open(name)
        try {
            ZipOutputStream(out.buffered()).use { fill(it) }
        } catch (failure: Throwable) {
            remove(backup)
            throw failure
        }
        reread()
    }

    fun delete(backup: PartitionBackup) {
        scope.launch(Dispatchers.IO) {
            remove(backup)
            reread()
        }
    }

    /** Reads the folder; [change] goes into the same update, so the end of a backup and the backup appear at once. */
    @Synchronized
    private fun reread(change: (State) -> State = { it }) {
        val found = runCatching { list() }.getOrDefault(emptyList())
        current.update { change(it).copy(found = found) }
    }

    /** Partitions to back up; missing ones are skipped (not every phone has fsc). */
    private fun partitions(kind: BackupKind) = when (kind) {
        BackupKind.SHANNON -> listOf("efs", "efs_backup", "modem_userdata", "persist")
        BackupKind.MEDIATEK -> listOf("nvdata", "nvcfg", "protect1", "protect2", "nvram")
        BackupKind.QUALCOMM -> listOf("modemst1", "modemst2", "fsg", "fsc")
    }

    private fun list(): List<PartitionBackup> {
        val tree = folder()
        val found = if (tree != null) {
            val dir = backupsDirectory(tree, create = false) ?: return emptyList()
            children(tree, DocumentsContract.getDocumentId(dir)).filter { it.name.endsWith(".zip") }
                .map { PartitionBackup(it.name, it.size, it.modified, it.uri, null) }
        } else {
            own.listFiles { file -> file.name.endsWith(".zip") }.orEmpty().map { PartitionBackup(it.name, it.length(), it.lastModified(), null, it) }
        }
        return found.sortedByDescending { it.modified }
    }

    /**
     * Reads the partitions (root) of a [kind] modem and writes the zip. [progress] gets the partition being read. Blocks
     * for a few seconds.
     */
    private fun take(kind: BackupKind, progress: (String) -> Unit) {
        val work = File(context.cacheDir, "partition_backup").apply { deleteRecursively(); mkdirs() }
        val uid = Process.myUid()
        val read = ArrayList<JSONObject>()
        try {
            // Shannon's and MediaTek's partitions are mounted file systems: flush pending writes first.
            if (kind != BackupKind.QUALCOMM) RootShell.run("sync", 30_000)
            for (name in partitions(kind)) {
                progress(name)
                // Copy the raw image to the app's cache; report the partition size and the copy's hash (a mounted
                // partition may change between two reads).
                val script = "f=\$(ls /dev/block/by-name/$name /dev/block/bootdevice/by-name/$name 2>/dev/null | head -1); [ -n \"\$f\" ] || exit 3; " +
                    "r=\$(readlink -f \$f); dd if=\$r of='${work.absolutePath}/$name.img' bs=1048576 2>/dev/null && chown $uid:$uid '${work.absolutePath}/$name.img' && " +
                    "echo \"\$(blockdev --getsize64 \$r) \$(sha256sum '${work.absolutePath}/$name.img' | cut -d' ' -f1) \$r\""
                val result = RootShell.run(script, 60_000) ?: throw IOException("root did not answer")
                if (result.code == 3) continue
                val parts = result.out.trim().split(" ")
                val image = File(work, "$name.img")
                if (result.code != 0 || parts.size < 3 || !image.isFile) throw IOException("$name could not be read")
                read += JSONObject().put("name", name).put("size", parts[0].toLongOrNull() ?: image.length()).put("sha256", parts[1]).put("device", parts[2])
            }
            if (read.isEmpty()) throw IOException("this phone has none of the modem's partitions")
            val name = PREFIX + SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date()) + ".zip"
            val manifest = JSONObject()
                .put("made", System.currentTimeMillis())
                .put("maker", Build.MANUFACTURER).put("model", Build.MODEL).put("device", Build.DEVICE)
                .put("fingerprint", Build.FINGERPRINT)
                .put("baseband", RootShell.run("getprop gsm.version.baseband")?.out?.trim().orEmpty())
                .put("modem", kind.name.lowercase(Locale.US))
                .put("partitions", JSONArray(read))
            val (out, backup) = open(name)
            try {
                ZipOutputStream(out.buffered()).use { zip ->
                    zip.putNextEntry(ZipEntry("manifest.json"))
                    zip.write(manifest.toString(2).toByteArray())
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("README.txt"))
                    zip.write(readme(read.map { it.getString("name") }, kind).toByteArray())
                    zip.closeEntry()
                    for (part in read) {
                        val image = File(work, part.getString("name") + ".img")
                        zip.putNextEntry(ZipEntry(image.name))
                        image.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            } catch (failure: Exception) {
                // Cut short (no space left), it would pass for a backup.
                remove(backup)
                throw failure
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun remove(backup: PartitionBackup) {
        backup.uri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
        backup.file?.delete()
    }

    /** A URI other apps can read the backup through (for sharing). */
    fun shareUri(backup: PartitionBackup): Uri = backup.uri ?: FileProvider.getUriForFile(context, context.packageName + ".files", backup.file!!)

    /** Opens the zip under the picked folder's `backups` (else the app's own), with where it is. */
    private fun open(name: String): Pair<OutputStream, PartitionBackup> {
        val tree = folder()
        if (tree != null) {
            val dir = backupsDirectory(tree, create = true) ?: throw IOException("the folder for the logs cannot be written")
            val uri = DocumentsContract.createDocument(resolver, dir, "application/zip", name) ?: throw IOException("the folder for the logs cannot be written")
            val backup = PartitionBackup(name, 0, 0, uri, null)
            val stream = runCatching { resolver.openOutputStream(uri) }.getOrNull()
            if (stream == null) {
                remove(backup)
                throw IOException("the folder for the logs cannot be written")
            }
            return stream to backup
        }
        own.mkdirs()
        val file = File(own, name)
        return file.outputStream() to PartitionBackup(name, 0, 0, null, file)
    }

    private fun readme(names: List<String>, kind: BackupKind): String = buildString {
        appendLine("Efira: a backup of the modem's partitions (${names.joinToString(", ")}) of this phone: ${Build.MANUFACTURER} ${Build.MODEL}.")
        appendLine("They hold all the modem keeps of itself: its file system (NV settings), the IMEI and the radio calibration.")
        if (kind != BackupKind.QUALCOMM) {
            appendLine("They are file systems the phone keeps mounted (the copy was taken while they were): never write them back")
            appendLine("while Android runs. Put back ONLY on this same phone, from the bootloader (fastboot), then reboot:")
            for (name in names) appendLine("  fastboot flash $name $name.img")
        } else {
            appendLine("Put back ONLY on this same phone, with root, the phone then rebooted:")
            for (name in names) appendLine("  dd if=$name.img of=/dev/block/by-name/$name")
        }
        appendLine("Check the images against manifest.json (sha256sum) before writing them.")
    }

    private class Child(val uri: Uri, val name: String, val directory: Boolean, val size: Long, val modified: Long)

    private fun backupsDirectory(tree: Uri, create: Boolean): Uri? = runCatching {
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        children(tree, treeId).firstOrNull { it.directory && it.name == BACKUPS }?.uri
            ?: if (create) DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, treeId), Document.MIME_TYPE_DIR, BACKUPS) else null
    }.getOrNull()

    private fun children(tree: Uri, parentId: String): List<Child> {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val out = ArrayList<Child>()
        runCatching {
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId), columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    out += Child(
                        DocumentsContract.buildDocumentUriUsingTree(tree, id), cursor.getString(1).orEmpty(), cursor.getString(2) == Document.MIME_TYPE_DIR,
                        if (cursor.isNull(3)) 0L else cursor.getLong(3), if (cursor.isNull(4)) 0L else cursor.getLong(4),
                    )
                }
            }
        }
        return out
    }

    private companion object {
        const val BACKUPS = "backups"
    }
}
