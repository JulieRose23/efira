package com.efira.app.modem.log

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * What Android 11+ lets an app without storage permission see of a folder in shared storage: the files this install made.
 * Those of an earlier install or of another build are neither listed nor deleted for it.
 *
 * A folder is listed from Android's index (MediaStore), by the exact case of the path its files were indexed under. The
 * storage takes any case and settles that one itself: a file written to "unsaved" may be indexed under an "Unsaved" that
 * is on disk, and is then missing from the listing of "unsaved". The index, asked directly, finds it in any case.
 */
internal open class SharedFiles(private val context: Context) {
    /** Names of the app's files in [folder], however the folder is spelt. */
    fun names(folder: File): List<String> = (listed(folder) + indexed(folder)).distinct()

    protected open fun listed(folder: File): List<String> = folder.list().orEmpty().asList()

    protected open fun indexed(folder: File): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val path = relative(folder) ?: return emptyList()
        val query = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(path.replace(WILDCARD, "\\\\$0") + "/"))
            // A file written by its path is pending until Android's next scan.
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val out = ArrayList<String>()
        runCatching {
            context.contentResolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), query, null)?.use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let(out::add)
            }
        }
        return out
    }

    /**
     * Whether [folder] holds files of other installs. Android lets an app rename a folder only if every file in it is the
     * app's, and says so (EPERM) before the storage does: the new name is that of a folder which isn't empty (ENOTEMPTY),
     * so nothing is renamed either way.
     */
    open fun holdsOthers(folder: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val taken = File(folder.parentFile, ".${context.packageName}")
        val inside = File(taken, "0")
        return try {
            if (!inside.mkdirs() && !inside.isDirectory) return false
            Os.rename(folder.path, taken.path)
            Os.rename(taken.path, folder.path)
            false
        } catch (refused: ErrnoException) {
            refused.errno == OsConstants.EPERM
        } finally {
            inside.delete()
            taken.delete()
        }
    }

    /** [folder] among the folders the user gave the app access to: the tree and the document's id. Null if in none. */
    open fun granted(folder: File): Pair<Uri, String>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return context.contentResolver.persistedUriPermissions.firstNotNullOfOrNull { grant ->
            if (grant.isReadPermission && grant.isWritePermission) under(grant.uri, folder)?.let { grant.uri to it } else null
        }
    }

    /** The id of [folder]'s document in [tree], spelt as [tree] spells it (the provider compares by case); null if it isn't in it. */
    fun under(tree: Uri, folder: File): String? {
        val wanted = document(folder) ?: return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()?.takeIf { tree.authority == PROVIDER } ?: return null
        return if (wanted.equals(id, ignoreCase = true) || wanted.startsWith("$id/", ignoreCase = true)) id + wanted.drop(id.length) else null
    }

    /** [folder] as a document, for the folder picker to open at. */
    fun uri(folder: File): Uri? = document(folder)?.let { DocumentsContract.buildDocumentUri(PROVIDER, it) }

    private fun document(folder: File): String? = relative(folder)?.let { "primary:$it" }

    private fun relative(folder: File): String? {
        val root = Environment.getExternalStorageDirectory().path + "/"
        return folder.path.takeIf { it.startsWith(root) }?.removePrefix(root)
    }

    private companion object {
        const val PROVIDER = "com.android.externalstorage.documents"
        val WILDCARD = Regex("""[\\%_]""")
    }
}
