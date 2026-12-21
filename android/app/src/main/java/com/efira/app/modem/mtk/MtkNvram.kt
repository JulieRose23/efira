package com.efira.app.modem.mtk

import android.os.Build
import com.efira.app.modem.qc.PartitionBackups
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry

/**
 * The modem's NVRAM records (root, a modem whose log the helper reads): names, sizes and layouts from the phone's own
 * database (MtkDatabase), each record read and written through the modem's NVRAM task (MtkNvramProtocol).
 *
 * A write changes only bit fields the database describes and [NvramGuard] allows, checked against the record as the
 * modem has it at that moment; the bytes before the app's first write are kept in [keptFile] before the write goes out,
 * and the record is read back after it. [note] puts a line into the live log.
 */
class MtkNvram(
    private val source: MediatekSource,
    private val scope: CoroutineScope,
    private val backups: PartitionBackups,
    private val keptFile: File,
    private val note: (String) -> Unit = {},
) {
    sealed interface Index {
        data object Loading : Index
        class Ready(val database: MtkDatabase) : Index
        class Failed(val why: String) : Index
    }

    private val current = MutableStateFlow<Index?>(null)
    val index: StateFlow<Index?> get() = current

    /** Reads the database once (again after a failure, or when [again]). */
    fun load(again: Boolean = false) {
        val now = current.value
        if (now is Index.Loading || (now is Index.Ready && !again)) return
        current.value = Index.Loading
        scope.launch(Dispatchers.IO) {
            keptState.value = readKept()
            current.value = try {
                val file = source.database()
                Index.Ready(MtkDatabase.read(file, java.io.File(file.parentFile, "mtk_nvram.json")))
            } catch (failure: Exception) {
                Index.Failed(failure.message ?: failure.javaClass.simpleName)
            }
        }
    }

    // One exchange at a time: the helper waits for one confirm.
    private val exchange = Mutex()
    private var access = 0

    /** Record [record] (from 1) of [lid]. */
    suspend fun read(lid: NvramLid, record: Int): NvramRead = withContext(Dispatchers.IO) {
        val database = (current.value as? Index.Ready)?.database ?: return@withContext NvramRead(lid, record, null, "the modem's database is not read")
        val protocol = database.protocol ?: return@withContext NvramRead(lid, record, null, "this modem's database names no NVRAM messages")
        exchange.withLock { readNow(database, protocol, lid, record) }
    }

    /** The next tag; 0 is the modem's own modules' tag, ours never is. Under [exchange]. */
    private fun nextTag(): Int {
        access = access % 255 + 1
        return access
    }

    /** A read under [exchange]. */
    private fun readNow(database: MtkDatabase, protocol: MtkNvramProtocol, lid: NvramLid, record: Int): NvramRead {
        val tag = nextTag()
        return try {
            val confirm = protocol.confirm(source.nvramExchange(protocol, protocol.readMessage(lid.number, record, tag), tag, protocol.readConfirm))
            when {
                confirm == null || confirm.access != tag -> NvramRead(lid, record, null, "an answer of another kind")
                confirm.lid != lid.number || confirm.record != record -> NvramRead(lid, record, null, "an answer for another record")
                confirm.result != 0 -> NvramRead(lid, record, null, "the modem refused: " + database.resultName(confirm.result))
                else -> NvramRead(lid, record, confirm.bytes, null)
            }
        } catch (failure: IOException) {
            NvramRead(lid, record, null, failure.message ?: "no answer")
        }
    }

    /** A write under [exchange]: null when the modem confirms it, else why not. */
    private fun writeNow(database: MtkDatabase, protocol: MtkNvramProtocol, lid: NvramLid, record: Int, bytes: ByteArray): String? {
        val tag = nextTag()
        val confirmId = protocol.writeConfirm ?: return "this modem's database names no NVRAM write"
        return try {
            val confirm = protocol.written(source.nvramExchange(protocol, protocol.writeMessage(lid.number, record, tag, bytes), tag, confirmId))
            when {
                confirm == null || confirm.access != tag -> "an answer of another kind"
                confirm.lid != lid.number || confirm.record != record -> "an answer for another record"
                confirm.result != 0 -> "the modem refused: " + database.resultName(confirm.result)
                else -> null
            }
        } catch (failure: IOException) {
            failure.message ?: "no answer"
        }
    }

    // ── Writing ──

    /** Whether records of [lid] can be written here at all: the database names the write, and [NvramGuard] allows it. */
    fun writable(database: MtkDatabase, lid: NvramLid): Boolean = database.protocol?.writeRequest != null && !NvramGuard.lid(lid)

    /** Whether [field] of a writable record may change. */
    fun changeable(field: NvramField): Boolean = NvramGuard.changeable(field)

    private val keptState = MutableStateFlow<List<NvramKept>>(emptyList())

    /** Records the app has written, newest first, with what they held before. */
    val kept: StateFlow<List<NvramKept>> get() = keptState

    private val wroteState = MutableStateFlow(false)

    /** Something was written since the app started: the modem reads its settings only when it starts. */
    val wrote: StateFlow<Boolean> get() = wroteState

    /** How a write went: the record as read back after it ([bytes]), and [failure] when it did not go as asked. */
    class Written(val bytes: ByteArray?, val failure: String?)

    /**
     * Writes [after] as record [record] of [lid], where the app last read [before]. Refused when the record now differs
     * from [before] (the modem changed it since), or when [after] changes a bit outside the fields that may change.
     */
    suspend fun write(lid: NvramLid, record: Int, before: ByteArray, after: ByteArray): Written = withContext(Dispatchers.IO) {
        val database = (current.value as? Index.Ready)?.database ?: return@withContext Written(null, "the modem's database is not read")
        val protocol = database.protocol ?: return@withContext Written(null, "this modem's database names no NVRAM messages")
        if (!writable(database, lid)) return@withContext Written(null, "this record is not written by the app")
        if (after.size != before.size) return@withContext Written(null, "a record of ${after.size} bytes instead of ${before.size}")
        val allowed = NvramGuard.changeableBits(database.fields(lid, before), before.size)
        if (before.indices.any { ((before[it].toInt() xor after[it].toInt()) and allowed[it].toInt().inv() and 0xFF) != 0 }) {
            return@withContext Written(null, "a change outside the fields that may change")
        }
        exchange.withLock {
            val now = readNow(database, protocol, lid, record)
            val current = now.bytes ?: return@withLock Written(null, now.failure)
            if (!current.contentEquals(before)) return@withLock Written(current, "the record changed since it was read; it is shown anew")
            if (current.contentEquals(after)) return@withLock Written(current, null)
            // Kept before the write goes out: the old bytes must survive whatever happens to the write.
            keep(lid, record, current, after)
            val refused = writeNow(database, protocol, lid, record, after)
            val back = readNow(database, protocol, lid, record).bytes
            settle(lid, record, back)
            val changed = summary(database, lid, current, after)
            note("NVRAM: ${lid.short} record $record " + (refused?.let { "not written ($it): $changed" } ?: "written: $changed"))
            if (refused == null) wroteState.value = true
            when {
                refused != null -> Written(back, refused)
                back == null -> Written(null, "written, but not read back")
                !back.contentEquals(after) -> Written(back, "written, but the modem kept something else")
                else -> Written(back, null)
            }
        }
    }

    /** Puts back the bits the app changed in each of [list]; null when all went back, else what did not. */
    suspend fun putBack(list: List<NvramKept>): String? = withContext(Dispatchers.IO) {
        val database = (current.value as? Index.Ready)?.database ?: return@withContext "the modem's database is not read"
        val protocol = database.protocol ?: return@withContext "this modem's database names no NVRAM messages"
        val failures = mutableListOf<String>()
        exchange.withLock {
            for (kept in list) {
                val lid = database.lids.firstOrNull { it.name == kept.lid }
                if (lid == null) {
                    failures += "${kept.short}: not in this modem's database"
                    continue
                }
                val now = readNow(database, protocol, lid, kept.record)
                val current = now.bytes
                if (current == null) {
                    failures += "${kept.short} ${kept.record}: " + now.failure
                    continue
                }
                if (current.size != kept.before.size) {
                    failures += "${kept.short} ${kept.record}: the record is ${current.size} bytes now, ${kept.before.size} before"
                    continue
                }
                if (kept.isBack(current)) {
                    settle(lid, kept.record, current)
                    continue
                }
                val restored = kept.restored(current)
                val refused = writeNow(database, protocol, lid, kept.record, restored)
                val back = readNow(database, protocol, lid, kept.record).bytes
                settle(lid, kept.record, back)
                note("NVRAM: ${lid.short} record ${kept.record} " + (refused?.let { "not put back ($it)" } ?: "put back"))
                if (refused == null) wroteState.value = true
                when {
                    refused != null -> failures += "${kept.short} ${kept.record}: $refused"
                    back == null || !kept.isBack(back) -> failures += "${kept.short} ${kept.record}: the modem kept something else"
                }
            }
        }
        failures.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /** Forgets the old bytes of [list]; the records stay as they are. */
    fun forget(list: List<NvramKept>) {
        val keys = list.map { it.key }.toSet()
        synchronized(keptState) {
            saveKept(keptState.value.filter { it.key !in keys })
        }
    }

    /** Notes [after] over [current] as the app's change, keeping the first old bytes. */
    private fun keep(lid: NvramLid, record: Int, current: ByteArray, after: ByteArray) = synchronized(keptState) {
        val list = keptState.value
        val old = list.firstOrNull { it.key == "${lid.name}.$record" }
        val before = old?.before?.takeIf { it.size == current.size } ?: current
        val mask = ByteArray(current.size) { i ->
            val earlier = old?.mask?.getOrNull(i)?.toInt() ?: 0
            (earlier or (current[i].toInt() xor after[i].toInt())).toByte()
        }
        val entry = NvramKept(lid.name, lid.number, record, System.currentTimeMillis(), before, mask)
        saveKept(listOf(entry) + list.filter { it.key != entry.key })
    }

    /** Drops the record's kept bytes once every bit the app changed is as it was: nothing left to put back. */
    private fun settle(lid: NvramLid, record: Int, now: ByteArray?) = synchronized(keptState) {
        val list = keptState.value
        val kept = list.firstOrNull { it.key == "${lid.name}.$record" } ?: return@synchronized
        if (now != null && now.size == kept.before.size && kept.isBack(now)) saveKept(list - kept)
    }

    /** The fields [after] changes, as "NAME 0 → 1"; bytes where it changes no field. */
    private fun summary(database: MtkDatabase, lid: NvramLid, before: ByteArray, after: ByteArray): String {
        val old = database.fields(lid, before)
        val new = database.fields(lid, after)
        val changes = old.indices.filter { old[it].value != new[it].value }.map { "${old[it].name} ${old[it].value} → ${new[it].value}" }
        return changes.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "${before.indices.count { before[it] != after[it] }} bytes"
    }

    private fun readKept(): List<NvramKept> = runCatching {
        if (!keptFile.isFile) return emptyList()
        val array = JSONArray(keptFile.readText())
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            NvramKept(o.getString("lid"), o.getInt("number"), o.getInt("record"), o.getLong("at"), hex(o.getString("before")), hex(o.getString("mask")))
        }
    }.getOrElse { emptyList() }

    /** Written at once and whole: the old bytes are the only way back. */
    private fun saveKept(list: List<NvramKept>) {
        val array = JSONArray()
        for (k in list) {
            array.put(
                JSONObject().put("lid", k.lid).put("number", k.number).put("record", k.record).put("at", k.at)
                    .put("before", k.before.joinToString("") { "%02x".format(it) }).put("mask", k.mask.joinToString("") { "%02x".format(it) }),
            )
        }
        keptFile.parentFile?.mkdirs()
        val temporary = File(keptFile.path + ".new")
        java.io.FileOutputStream(temporary).use { out ->
            out.write(array.toString(1).toByteArray())
            out.fd.sync()
        }
        if (!temporary.renameTo(keptFile)) throw IOException("the old bytes could not be kept")
        keptState.value = list
    }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { ((Character.digit(text[2 * it], 16) shl 4) or Character.digit(text[2 * it + 1], 16)).toByte() }

    /** All records into one zip: [done] of [total] read so far, [running] while it goes, then [file] or [error]. */
    data class Export(val done: Int = 0, val total: Int = 0, val running: Boolean = false, val file: String? = null, val error: String? = null, val failed: Int = 0)

    private val exporting = MutableStateFlow(Export())
    val export: StateFlow<Export> get() = exporting
    private var exportJob: Job? = null

    /**
     * Reads every record of every LID into a zip beside the partition backups: index.json (each LID, its records'
     * results), and a file per record read, `<LID>.<record>.bin`. Runs in [scope], so it outlives the page.
     */
    fun exportAll() {
        if (exporting.value.running) return
        val database = (current.value as? Index.Ready)?.database ?: return
        val lids = database.lids
        val total = lids.sumOf { it.records }
        exporting.value = Export(0, total, running = true)
        exportJob = scope.launch(Dispatchers.IO) {
            val name = "modem_nvram_" + Build.MODEL.replace(Regex("[^A-Za-z0-9]+"), "-") + "_" + SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date()) + ".zip"
            var failed = 0
            try {
                backups.writeZip(name) { zip ->
                    val list = JSONArray()
                    var done = 0
                    for (lid in lids) {
                        val records = JSONArray()
                        for (record in 1..lid.records) {
                            ensureActive()
                            val read = read(lid, record)
                            val bytes = read.bytes
                            if (bytes != null) {
                                zip.putNextEntry(ZipEntry("${lid.name}.$record.bin"))
                                zip.write(bytes)
                                zip.closeEntry()
                                records.put(JSONObject().put("record", record).put("size", bytes.size))
                            } else {
                                failed++
                                records.put(JSONObject().put("record", record).put("failure", read.failure))
                            }
                            done++
                            exporting.update { it.copy(done = done, failed = failed) }
                        }
                        list.put(
                            JSONObject().put("name", lid.name).put("lid", lid.number).put("records", lid.records)
                                .put("struct", lid.struct ?: JSONObject.NULL).put("guarded", lid.guarded).put("read", records),
                        )
                    }
                    zip.putNextEntry(ZipEntry("index.json"))
                    zip.write(
                        JSONObject().put("made", System.currentTimeMillis()).put("maker", Build.MANUFACTURER).put("model", Build.MODEL)
                            .put("fingerprint", Build.FINGERPRINT).put("baseband", Build.getRadioVersion() ?: "").put("lids", list).toString(1).toByteArray(),
                    )
                    zip.closeEntry()
                }
                exporting.update { it.copy(running = false, file = name, error = null) }
            } catch (failure: Exception) {
                exporting.update { it.copy(running = false, file = null, error = failure.message ?: failure.javaClass.simpleName) }
            }
        }
    }

    fun stopExport() {
        exportJob?.cancel()
    }
}
