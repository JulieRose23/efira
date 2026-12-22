package com.efira.app.modem.log

import org.json.JSONObject
import org.tukaani.xz.FinishableWrapperOutputStream
import org.tukaani.xz.LZMA2InputStream
import org.tukaani.xz.LZMA2Options
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * A modem log on disk (`*.mlog`): "UKMLOG", the format version, a JSON header (when and on what device it was
 * written), then chunks. A chunk is a few minutes of records packed on its own (LZMA2 by default) behind a 44-byte
 * header: codec, kind, dictionary, raw and packed length, record count, the earliest and the latest record's time, CRC
 * of the packed bytes. Older versions wrote the first record's time for the earliest, and the next chunk may begin
 * before this one ends: what must be exact goes by the records' own times ([StoredChunk]). Any chunk reads without the
 * ones before it, so browsing a log unpacks only the chunks the cursor is in.
 *
 * While a log is being written its end is an open chunk: an 8-byte mark, then the records unpacked, one write each.
 * When the chunk is full it is packed in place of the open one and a new open one begins. A log the app couldn't close
 * (it was killed) thus loses at most a half-written record: it is read with its open end.
 *
 * A chunk's kind (the byte after the codec; older apps skip it) separates records from raw DIAG data ([DIAG]:
 * [DiagRecord]s). Those come in chunks of their own, inserted before the open end as they fill ([LogWriter.insert]);
 * [open] lists them separately ([OpenedLog.diag]), so nothing that reads a log for its pages unpacks them. Older apps
 * read them as chunks of unknown records.
 */
object LogFormat {
    const val EXTENSION = "mlog"
    const val VERSION = 1
    private val MAGIC = "UKMLOG".toByteArray(Charsets.US_ASCII)
    private const val CHUNK_MAGIC = 0x31434B55 // "UKC1"
    private const val OPEN_MAGIC = 0x314F4B55 // "UKO1"
    const val CHUNK_HEADER = 44
    const val OPEN_HEADER = 8

    const val STORED = 0
    const val DEFLATE = 1
    const val LZMA2 = 2

    /** Codec of the open end of a log being written (or cut short): unpacked records, no CRC, to the end of file. */
    const val OPEN = 3

    /** Chunk kinds: log records, or raw DIAG data ([DiagRecord]s only). */
    const val RECORDS = 0
    const val DIAG = 1

    fun openHeader(): ByteArray = ByteSink(OPEN_HEADER).apply {
        u32(OPEN_MAGIC)
        u32(0)
    }.toByteArray()

    /** The file's start: magic, version, a spare byte, the JSON header's length and the header. */
    fun header(meta: LogMeta): ByteArray = header(meta.toJson())

    private fun header(about: JSONObject): ByteArray {
        val json = about.toString().toByteArray(Charsets.UTF_8)
        val sink = ByteSink(MAGIC.size + 6 + json.size)
        sink.bytes(MAGIC)
        sink.byte(VERSION)
        sink.byte(0)
        sink.u32(json.size)
        sink.bytes(json)
        return sink.toByteArray()
    }

    /** The header of the log in [channel] for a part of it starting at [from]: what a later version says there stays. */
    internal fun headerFrom(channel: FileChannel, from: Long): ByteArray {
        val about = JSONObject(String(description(ChannelInput(channel)), Charsets.UTF_8))
        return header(if (from > about.optLong("startedAt")) about.put("startedAt", from) else about)
    }

    fun chunkHeader(chunk: PackedChunk): ByteArray {
        val sink = ByteSink(CHUNK_HEADER)
        sink.u32(CHUNK_MAGIC)
        sink.byte(chunk.codec)
        sink.byte(chunk.kind)
        sink.u16(0)
        sink.u32(chunk.dictionary)
        sink.u32(chunk.rawLength)
        sink.u32(chunk.packed.size)
        sink.u32(chunk.records)
        sink.i64(chunk.firstAt)
        sink.i64(chunk.lastAt)
        sink.u32(chunk.crc)
        return sink.toByteArray()
    }

    /** The file doesn't start with the modem log magic. */
    class NotALog : IOException("not a modem log")

    /** A modem log in a format newer than this app reads ([VERSION]). */
    class NewerFormat(version: Int) : IOException("a newer log format ($version)")

    /** How many leading bytes [check] needs. */
    val CHECKED: Int get() = MAGIC.size + 1

    /** Checks a file's first [CHECKED] bytes (fewer if it is shorter); throws [NotALog] or [NewerFormat]. */
    fun check(start: ByteArray) {
        if (start.size < CHECKED || !start.copyOf(MAGIC.size).contentEquals(MAGIC)) throw NotALog()
        val version = start[MAGIC.size].toInt() and 0xFF
        if (version > VERSION) throw NewerFormat(version)
    }

    /**
     * Reads [file]'s header and the location of each whole chunk; throws if it is not a modem log. Without [openEnd]
     * the open end is left out unread: a log being written rewrites it at any moment. The overloads are for the viewers'
     * Java readers.
     */
    @JvmOverloads
    fun open(file: File, openEnd: Boolean = true): OpenedLog = RandomAccessFile(file, "r").use { open(it.channel, openEnd) }

    /** [open] through [channel], for a log in a folder the app reaches only through the provider. */
    @JvmOverloads
    fun open(channel: FileChannel, openEnd: Boolean = true): OpenedLog {
        val input = ChannelInput(channel)
        val meta = LogMeta.fromJson(JSONObject(String(description(input), Charsets.UTF_8)))
        val chunks = ArrayList<ChunkInfo>()
        val diag = ArrayList<ChunkInfo>()
        val length = input.length()
        var at = input.position
        val header = ByteArray(CHUNK_HEADER)
        while (at + OPEN_HEADER <= length) {
            input.seek(at)
            try {
                input.readFully(header, 0, minOf(CHUNK_HEADER.toLong(), length - at).toInt())
            } catch (gone: EOFException) {
                // A log being written: its end was taken away a moment ago to be written anew.
                if (openEnd) throw gone
                break
            }
            val source = ByteSource(header)
            val magic = source.u32()
            if (magic == OPEN_MAGIC) {
                if (!openEnd) break
                // The open end: decoded to learn its times.
                val data = at + OPEN_HEADER
                val raw = ByteArray((length - data).toInt()).also { input.seek(data); input.readFully(it) }
                val records = decode(raw)
                if (records.isNotEmpty()) chunks += ChunkInfo(data, OPEN, 0, raw.size, raw.size, records.size, records.minOf { it.at }, records.maxOf { it.at }, 0)
                if (records.isNotEmpty() || raw.size < HALF_RECORD) at = length
                break
            }
            if (magic != CHUNK_MAGIC || at + CHUNK_HEADER > length) break
            val codec = source.byte()
            val kind = source.byte()
            source.skip(2)
            val dictionary = source.u32()
            val raw = source.u32()
            val packed = source.u32()
            val records = source.u32()
            val first = source.i64()
            val last = source.i64()
            val crc = source.u32()
            val data = at + CHUNK_HEADER
            // An unfinished chunk ends the log.
            if (packed < 0 || data + packed > length) break
            if (kind == DIAG) diag += ChunkInfo(data, codec, dictionary, raw, packed, records, first, last, crc, kind)
            else chunks += ChunkInfo(data, codec, dictionary, raw, packed, records, first, last, crc, kind)
            at = data + packed
        }
        return OpenedLog(meta, chunks, length, diag).also { if (openEnd) it.readTo = at }
    }

    /** The JSON after the file's magic and version; [input] is then at the first chunk. */
    private fun description(input: ChannelInput): ByteArray {
        val start = ByteArray(MAGIC.size + 6)
        input.readFully(start)
        check(start)
        val head = ByteSource(start, MAGIC.size)
        head.byte()
        head.byte()
        val length = head.u32()
        if (length < 0 || length > 1 shl 20) throw IOException("bad header")
        return ByteArray(length).also(input::readFully)
    }

    /** Reads at its own position, like RandomAccessFile. */
    private class ChannelInput(private val channel: FileChannel) {
        var position = 0L
            private set

        fun length(): Long = channel.size()

        fun seek(at: Long) {
            position = at
        }

        fun readFully(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
            val buffer = ByteBuffer.wrap(bytes, offset, length)
            while (buffer.hasRemaining()) {
                val read = channel.read(buffer, position)
                if (read < 0) throw EOFException()
                position += read
            }
        }
    }

    /** Reads a chunk's records from [file]; a damaged chunk yields what could be read before the damage. */
    fun records(file: File, chunk: ChunkInfo): List<LogRecord> {
        val packed = RandomAccessFile(file, "r").use { input ->
            input.seek(chunk.offset)
            ByteArray(chunk.packedLength).also(input::readFully)
        }
        return records(packed, chunk)
    }

    /** [records] through [channel], for a log in a folder the app reaches only through the provider. */
    fun records(channel: FileChannel, chunk: ChunkInfo): List<LogRecord> = records(packed(channel, chunk), chunk)

    private fun records(packed: ByteArray, chunk: ChunkInfo): List<LogRecord> = decode(unpacked(packed, chunk), chunk.records)

    /** A chunk's bytes as they are in the file. */
    internal fun packed(channel: FileChannel, chunk: ChunkInfo): ByteArray =
        ByteArray(chunk.packedLength).also { ChannelInput(channel).apply { seek(chunk.offset) }.readFully(it) }

    /** [packed]'s records as stored; throws if the chunk is damaged. The open end is stored unpacked, without a CRC. */
    internal fun unpacked(packed: ByteArray, chunk: ChunkInfo): ByteArray {
        if (chunk.codec == OPEN) return packed
        val crc = CRC32().apply { update(packed) }.value.toInt()
        if (crc != chunk.crc) throw IOException("chunk damaged")
        return unpack(packed, chunk.codec, chunk.dictionary, chunk.rawLength)
    }

    /**
     * Packs the open, unpacked end of a log the app couldn't close, like any chunk. Written to a side file and renamed
     * into place, so a log is never half-repacked. False if there was nothing to do (or it isn't a log).
     */
    fun repack(file: File): Boolean {
        val opened = runCatching { open(file) }.getOrNull() ?: return false
        val tail = opened.chunks.lastOrNull()?.takeIf { it.codec == OPEN } ?: return false
        val raw = RandomAccessFile(file, "r").use { input ->
            input.seek(tail.offset)
            ByteArray(tail.rawLength).also(input::readFully)
        }
        val packed = pack(raw, raw.size, tail.records, tail.firstAt, tail.lastAt)
        val aside = File(file.parentFile, file.name + ".part")
        val modified = file.lastModified()
        try {
            RandomAccessFile(file, "r").use { input ->
                aside.outputStream().use { out ->
                    val head = ByteArray((tail.offset - OPEN_HEADER).toInt())
                    input.seek(0)
                    input.readFully(head)
                    out.write(head)
                    out.write(chunkHeader(packed))
                    out.write(packed.packed)
                    out.fd.sync()
                }
            }
            // File.renameTo does not replace an existing file on Windows (the desktop viewer's copy of a live log).
            Files.move(aside.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            // Keep the mtime: the last unsaved sessions are told by it.
            file.setLastModified(modified)
        } finally {
            aside.delete()
        }
        return true
    }

    fun decode(raw: ByteArray, expected: Int = 0): List<LogRecord> {
        val codec = RecordCodec()
        val source = ByteSource(raw)
        val out = ArrayList<LogRecord>(expected)
        try {
            while (source.remaining > 0) codec.read(source)?.let(out::add)
        } catch (_: EOFException) {
            // The rest of a damaged chunk is dropped.
        }
        return out
    }

    /**
     * Packs [raw] with [codec]. LZMA2's dictionary is as large as the chunk needs and no larger (memory); [preset] is
     * how hard it tries (for DEFLATE the level, 9 for LZMA2's default). [kind] is the chunk's ([RECORDS], [DIAG]).
     */
    fun pack(
        raw: ByteArray, length: Int, records: Int, firstAt: Long, lastAt: Long, codec: Int = LZMA2,
        kind: Int = RECORDS, preset: Int = LZMA2Options.PRESET_DEFAULT,
    ): PackedChunk {
        var dictionary = 0
        val packed = when (codec) {
            LZMA2 -> {
                dictionary = Integer.highestOneBit(maxOf(length, LZMA2Options.DICT_SIZE_MIN) - 1) shl 1
                val options = LZMA2Options(preset).apply {
                    dictSize = dictionary.coerceIn(LZMA2Options.DICT_SIZE_MIN, MAX_DICTIONARY)
                    if (preset == LZMA2Options.PRESET_DEFAULT) {
                        // Hash chains instead of binary trees: records pack 2–3.5 times as fast, 1–3 % bigger. A log being
                        // written packs half a megabyte every minute, for as long as the phone is read.
                        matchFinder = LZMA2Options.MF_HC4
                        niceLen = 48
                        depthLimit = 24
                    }
                }
                dictionary = options.dictSize
                val buffer = ByteArrayOutputStream(length / 6 + 64)
                options.getOutputStream(FinishableWrapperOutputStream(buffer)).use { it.write(raw, 0, length) }
                buffer.toByteArray()
            }
            DEFLATE -> {
                val level = if (preset == LZMA2Options.PRESET_DEFAULT) Deflater.BEST_COMPRESSION else preset
                val deflater = Deflater(level, true)
                try {
                    deflater.setInput(raw, 0, length)
                    deflater.finish()
                    val buffer = ByteArrayOutputStream(length / 4 + 64)
                    val step = ByteArray(16 * 1024)
                    while (!deflater.finished()) buffer.write(step, 0, deflater.deflate(step))
                    buffer.toByteArray()
                } finally {
                    deflater.end()
                }
            }
            else -> raw.copyOf(length)
        }
        val crc = CRC32().apply { update(packed) }.value.toInt()
        return PackedChunk(codec, dictionary, length, packed, records, firstAt, lastAt, crc, kind)
    }

    /**
     * Copies [channel]'s log to [out] without its raw DIAG: header, record chunks and the open end, byte for byte
     * (nothing repacked). For efira.app, which has no use for DIAG and takes logs up to 64 MB, and for the debug
     * archive. Returns the bytes written.
     */
    fun withoutDiag(channel: FileChannel, out: java.io.OutputStream): Long {
        val opened = open(channel)
        val input = ChannelInput(channel)
        var written = 0L
        fun copy(from: Long, length: Long) {
            val step = ByteArray(256 * 1024)
            var at = from
            while (at < from + length) {
                val n = minOf(step.size.toLong(), from + length - at).toInt()
                input.seek(at)
                input.readFully(step, 0, n)
                out.write(step, 0, n)
                at += n
            }
            written += length
        }
        val firstChunk = (opened.chunks.map { it.offset - if (it.codec == OPEN) OPEN_HEADER else CHUNK_HEADER } +
            opened.diag.map { it.offset - CHUNK_HEADER }).minOrNull() ?: opened.size
        copy(0, firstChunk)
        for (chunk in opened.chunks) {
            if (chunk.codec == OPEN) copy(chunk.offset - OPEN_HEADER, opened.size - chunk.offset + OPEN_HEADER)
            else copy(chunk.offset - CHUNK_HEADER, CHUNK_HEADER + chunk.packedLength.toLong())
        }
        return written
    }

    private fun unpack(packed: ByteArray, codec: Int, dictionary: Int, rawLength: Int): ByteArray = when (codec) {
        LZMA2 -> {
            val out = ByteArray(rawLength)
            LZMA2InputStream(packed.inputStream(), dictionary.coerceAtLeast(LZMA2Options.DICT_SIZE_MIN)).use { input ->
                var at = 0
                while (at < rawLength) {
                    val read = input.read(out, at, rawLength - at)
                    if (read < 0) break
                    at += read
                }
                if (at < rawLength) out.copyOf(at) else out
            }
        }
        DEFLATE -> {
            val inflater = Inflater(true)
            try {
                inflater.setInput(packed)
                val out = ByteArray(rawLength)
                var at = 0
                while (at < rawLength && !inflater.finished()) {
                    val read = inflater.inflate(out, at, rawLength - at)
                    if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                    at += read
                }
                if (at < rawLength) out.copyOf(at) else out
            } finally {
                inflater.end()
            }
        }
        STORED -> packed
        else -> throw IOException("unknown packing $codec")
    }

    private const val MAX_DICTIONARY = 4 shl 20

    /** A record cut short as it was written leaves less than this on the open end (but for a floor plan's picture). */
    internal const val HALF_RECORD = 64 * 1024
}

/**
 * A log's description of itself. Besides when and on what phone: the app version that wrote it and the root helpers
 * it ships, the chip, and the modem and phone firmware. A modem behaves by its firmware (some report one SIM's cell
 * for the other now and then), and a shared log is read without the phone. Older logs have only the first five
 * fields. Nothing that identifies the subscriber or the SIM (IMSI, ICCID, number) is ever stored here.
 */
class LogMeta(
    val startedAt: Long,
    /** Version of the app that wrote it ("-debug" appended for a debug build). */
    val app: String,
    /** The phone: maker and model. */
    val device: String,
    val android: Int,
    /** Time zone it was written in, so times read back as they were seen. */
    val zone: String,
    /** Commit the app was built from, with "+" for uncommitted changes. */
    val commit: String? = null,
    /** Chip maker and model as Android names them (Android 12+), else the board's hardware name. */
    val chip: String? = null,
    /** The modem's firmware (Android's baseband version). */
    val baseband: String? = null,
    /** The phone's firmware name (Build.DISPLAY; custom ROMs name themselves here), and the build fingerprint. */
    val firmware: String? = null,
    val fingerprint: String? = null,
    /** Versions of the root helpers the APK ships, by name (a running helper of another version is replaced). */
    val helpers: Map<String, String> = emptyMap(),
    /** An anonymized copy ([AnonymousLog]): its identities and dates are made up. */
    val anonymous: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("format", LogFormat.VERSION).put("startedAt", startedAt).put("app", app)
        .put("device", device).put("android", android).put("zone", zone).apply {
            commit?.let { put("commit", it) }
            chip?.let { put("chip", it) }
            baseband?.let { put("baseband", it) }
            firmware?.let { put("firmware", it) }
            fingerprint?.let { put("fingerprint", it) }
            if (helpers.isNotEmpty()) put("helpers", JSONObject(helpers as Map<*, *>))
            if (anonymous) put("anonymous", true)
        }

    companion object {
        fun fromJson(json: JSONObject) = LogMeta(
            startedAt = json.optLong("startedAt"), app = json.optString("app"), device = json.optString("device"),
            android = json.optInt("android"), zone = json.optString("zone"),
            commit = json.text("commit"), chip = json.text("chip"), baseband = json.text("baseband"),
            firmware = json.text("firmware"), fingerprint = json.text("fingerprint"),
            helpers = json.optJSONObject("helpers")?.let { all -> all.keys().asSequence().associateWith { all.optString(it) } }.orEmpty(),
            anonymous = json.optBoolean("anonymous"),
        )

        private fun JSONObject.text(key: String): String? = optString(key).takeIf { has(key) && it.isNotEmpty() }
    }
}

class PackedChunk(
    val codec: Int, val dictionary: Int, val rawLength: Int, val packed: ByteArray, val records: Int, val firstAt: Long, val lastAt: Long, val crc: Int,
    val kind: Int = LogFormat.RECORDS,
)

/** A complete chunk in a file: where its packed bytes start ([offset]) and its header fields. */
class ChunkInfo(
    val offset: Long, val codec: Int, val dictionary: Int, val rawLength: Int, val packedLength: Int, val records: Int,
    val firstAt: Long, val lastAt: Long, val crc: Int, val kind: Int = LogFormat.RECORDS,
)

/** A log's header and chunks: [chunks] holds the records' (open end last, if any), [diag] the raw DIAG ones. */
class OpenedLog(val meta: LogMeta, val chunks: List<ChunkInfo>, val size: Long, val diag: List<ChunkInfo> = emptyList()) {
    /**
     * Where the chunks end: before [size] if what follows is none (a damaged header, a file cut short). Not told of a
     * log opened without its open end: what follows is being written.
     */
    internal var readTo: Long = size

    val firstAt: Long? get() = chunks.firstOrNull()?.firstAt
    val lastAt: Long? get() = chunks.lastOrNull()?.lastAt
}

/**
 * Collects records into chunks: a chunk fills in memory and is packed and appended when it is big or old enough (or
 * reading pauses). [add] only encodes; [seal] hands the chunk over for packing, which may run on another thread.
 */
internal class ChunkBuilder {
    private val sink = ByteSink(64 * 1024)
    private var codec = RecordCodec()
    var records = 0
        private set

    /** Time of the first record: the chunk's age counts from it. */
    var startedAt = 0L
        private set

    /** The earliest and the latest record's time; the earliest is often not the first's. */
    var firstAt = 0L
        private set
    var lastAt = 0L
        private set
    val rawSize: Int get() = sink.size

    /** Encodes [record] into the chunk and returns its bytes, for the log's open end. */
    fun add(record: LogRecord): ByteArray {
        val from = sink.size
        put(record)
        return sink.copyFrom(from)
    }

    /** Encodes [record] without returning its bytes (raw DIAG chunks never go on the open end). */
    fun put(record: LogRecord) {
        if (records == 0) {
            startedAt = record.at
            firstAt = record.at
        }
        firstAt = minOf(firstAt, record.at)
        codec.write(sink, record)
        records++
        lastAt = maxOf(lastAt, record.at)
    }

    /** The chunk's bytes so far, as its records went onto the log's open end. */
    fun openBytes(): ByteArray = sink.toByteArray()

    /** Returns the chunk's bytes and counts and starts afresh (the next chunk's delta encoding restarts). */
    fun seal(): SealedChunk? {
        if (records == 0) return null
        val sealed = SealedChunk(sink.toByteArray(), records, firstAt, lastAt)
        sink.reset()
        codec = RecordCodec()
        records = 0
        startedAt = 0
        firstAt = 0
        lastAt = 0
        return sealed
    }
}

internal class SealedChunk(val raw: ByteArray, val records: Int, val firstAt: Long, val lastAt: Long) {
    fun pack(codec: Int = LogFormat.LZMA2, kind: Int = LogFormat.RECORDS, preset: Int = org.tukaani.xz.LZMA2Options.PRESET_DEFAULT): PackedChunk =
        LogFormat.pack(raw, raw.size, records, firstAt, lastAt, codec, kind, preset)
}

/**
 * Writes a log file: its header, then records into the open end as they come ([append]), each full chunk packed in
 * place of the open end ([seal]). Single-threaded (the session's writing thread).
 */
internal class LogWriter(val file: File, meta: LogMeta) : AutoCloseable {
    private val out: RandomAccessFile

    /** Offset of the open end's mark. */
    private var openStart: Long

    init {
        file.parentFile?.mkdirs()
        out = RandomAccessFile(file, "rw")
        out.setLength(0)
        out.write(LogFormat.header(meta))
        openStart = out.filePointer
        out.write(LogFormat.openHeader())
    }

    /** Appends a record's bytes to the open end. They reach the OS at once, so a killed app loses nothing. */
    fun append(bytes: ByteArray) {
        out.write(bytes)
    }

    /** Replaces the open end with [chunk] and starts a new one. Returns where the packed bytes start. */
    fun seal(chunk: PackedChunk): Long {
        out.setLength(openStart)
        out.seek(openStart)
        val offset = openStart + LogFormat.CHUNK_HEADER
        out.write(LogFormat.chunkHeader(chunk) + chunk.packed)
        openStart = out.filePointer
        out.write(LogFormat.openHeader())
        runCatching { out.fd.sync() }
        return offset
    }

    /**
     * Inserts a chunk of another kind (raw DIAG) before the open end, then rewrites the open end after it ([open]: the
     * records of the chunk being filled, from [ChunkBuilder.openBytes]).
     */
    fun insert(chunk: PackedChunk, open: ByteArray) {
        out.setLength(openStart)
        out.seek(openStart)
        out.write(LogFormat.chunkHeader(chunk) + chunk.packed)
        openStart = out.filePointer
        out.write(LogFormat.openHeader())
        out.write(open)
    }

    fun sync() {
        runCatching { out.fd.sync() }
    }

    /** Drops an empty open end. */
    override fun close() {
        runCatching {
            if (out.length() <= openStart + LogFormat.OPEN_HEADER) out.setLength(openStart)
            out.close()
        }
    }
}
