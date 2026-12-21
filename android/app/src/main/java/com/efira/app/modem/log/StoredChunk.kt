package com.efira.app.modem.log

import java.io.EOFException
import java.nio.channels.FileChannel
import java.util.zip.CRC32

/**
 * A chunk unpacked and taken apart into its records as they are stored: kind, time, body. A part of it can then be
 * written again without losing what this version doesn't know (a later kind, a later addition to a known one), and
 * records are told by their own times: those in the chunk's header are outside its checksum, and older versions wrote
 * the first record's there, not the earliest.
 */
internal class StoredChunk private constructor(private val info: ChunkInfo, private val packed: ByteArray, private val raw: ByteArray) {
    /** A record: its body is [from] until [until] in the chunk's bytes. */
    class Piece(val kind: Int, val at: Long, val from: Int, val until: Int) {
        /** As this version reads it; null for a later kind, and for what follows a body it can't read. */
        var record: LogRecord? = null

        /** This version writes the same body. */
        var same = false

        /** Of its time and what it holds, not of how it is stored: the same wherever the record is. */
        var hash = 0L
    }

    var pieces: List<Piece> = emptyList()
        private set
    private var firstAt = Long.MAX_VALUE
    private var lastAt = Long.MIN_VALUE

    /** Bytes after the last record that reads. */
    private var rest = 0

    /** This version's reader stopped at a whole record: in the open end, which has no checksum, that is damage. */
    private var stopped = false

    /** Bytes at the open end that damage made unreadable; a last record cut short as it was written is none. */
    val unread: Int get() = if (info.codec == LogFormat.OPEN && (stopped || rest >= LogFormat.HALF_RECORD)) rest else 0

    /** Of a kind of chunk a later version made for something else than records this one knows. */
    val foreign: Boolean get() = info.kind != LogFormat.RECORDS && info.kind != LogFormat.DIAG && (rest > 0 || pieces.any { !it.same })

    /**
     * Later records may be stored as steps from this one. Of one this version can't read it has to be assumed; raw DIAG
     * is stored whole.
     */
    private fun leads(piece: Piece): Boolean = when (piece.record) {
        is RoundRecord, is SdmRoundRecord, is SignalRecord, is PlaceRecord -> true
        null -> info.kind != LogFormat.DIAG
        else -> false
    }

    private fun walk() {
        val source = ByteSource(raw)
        val out = ArrayList<Piece>(info.records.coerceIn(0, 1 shl 16))
        var at = 0L
        try {
            while (source.remaining > 0) {
                val kind = source.byte()
                at += source.zigzag()
                val length = source.varintInt()
                val from = source.at
                source.skip(length)
                out += Piece(kind, at, from, source.at)
            }
        } catch (_: EOFException) {
        }
        pieces = out
    }

    /** Reads the records. What follows one this version's reader stops at stays bytes; in the open end it is left out. */
    private fun decode() {
        val source = ByteSource(raw)
        val reader = RecordCodec()
        val writer = Body()
        for ((index, piece) in pieces.withIndex()) {
            val record = try {
                reader.read(source)
            } catch (_: Exception) {
                stopped = true
                if (info.codec == LogFormat.OPEN) pieces = pieces.subList(0, index)
                return
            }
            check(source.at == piece.until)
            piece.record = record ?: continue
            piece.same = writer.of(record).matches(raw, piece.from, piece.until)
        }
    }

    private fun sum() {
        val alone = Body()
        for (piece in pieces) {
            firstAt = minOf(firstAt, piece.at)
            lastAt = maxOf(lastAt, piece.at)
            val record = piece.record
            piece.hash = if (record != null && piece.same && leads(piece)) alone.hash(record) else hash(piece.kind, piece.at, raw, piece.from, piece.until)
        }
    }

    /** All of its records. */
    fun total() = Sum().also { sum -> pieces.forEach { sum.add(it.hash) } }

    /** The chunk as it is, its header telling its records rightly. */
    fun whole() = PackedChunk(info.codec, info.dictionary, raw.size, packed, pieces.size, firstAt, lastAt, info.crc, info.kind)

    /** Makes a chunk of some of this one's records, given in order: each either [keep] or [drop]. */
    inner class Cut {
        private val body = Body()
        private val sink = ByteSink(64 * 1024)
        private var at = 0L
        private var first = Long.MAX_VALUE
        private var last = Long.MIN_VALUE
        private var count = 0

        /** Something later records may be steps from was left out: steps are taken anew. */
        private var stepped = false

        /** False if the record can't go along: it may be a step from one left out, and this version can't tell. */
        fun keep(piece: Piece): Boolean {
            if (stepped && !piece.same && leads(piece)) return false
            piece.record?.let(body::of)
            sink.byte(piece.kind)
            sink.zigzag(piece.at - at)
            at = piece.at
            val bytes = if (piece.same) body.bytes else raw
            val from = if (piece.same) body.from else piece.from
            val until = if (piece.same) body.until else piece.until
            sink.varint(until - from)
            sink.bytes(bytes, from, until - from)
            first = minOf(first, at)
            last = maxOf(last, at)
            count++
            return true
        }

        fun drop(piece: Piece) {
            stepped = stepped || leads(piece)
        }

        /** Null if nothing was kept. */
        fun seal(): PackedChunk? = if (count == 0) null else LogFormat.pack(
            sink.bytes, sink.size, count, first, last, kind = info.kind,
            preset = if (info.kind == LogFormat.DIAG) LogCut.DIAG_PRESET else org.tukaani.xz.LZMA2Options.PRESET_DEFAULT,
        )
    }

    /** A record's body as this version writes it, in [bytes] [from] until [until]. */
    private class Body {
        private var codec = RecordCodec()
        private val sink = ByteSink()
        val bytes: ByteArray get() = sink.bytes
        var from = 0
            private set
        val until: Int get() = sink.size

        /** Stored after those before it or, [alone], as the first in a chunk. */
        fun of(record: LogRecord, alone: Boolean = false): Body {
            if (alone) codec = RecordCodec()
            sink.reset()
            codec.write(sink, record)
            from = ByteSource(sink.bytes, 0, sink.size).run { byte(); zigzag(); varintInt(); at }
            return this
        }

        fun hash(record: LogRecord): Long {
            of(record, alone = true)
            return hash(bytes[0].toInt(), record.at, bytes, from, until)
        }

        fun matches(other: ByteArray, from: Int, until: Int): Boolean {
            if (until - from != this.until - this.from) return false
            for (index in from until until) if (other[index] != bytes[this.from + index - from]) return false
            return true
        }
    }

    /** Records counted and summed up by what they hold ([Piece.hash]), in any order and however they are stored. */
    class Sum {
        private var count = 0L
        private var sum = 0L

        fun add(hash: Long) {
            sum += hash
            count++
        }

        operator fun plusAssign(other: Sum) {
            count += other.count
            sum += other.sum
        }

        fun same(other: Sum): Boolean = count == other.count && sum == other.sum
    }

    companion object {
        /** Chunk [info] of the log in [channel]; null if it is damaged. Raw DIAG is not decoded. */
        fun read(channel: FileChannel, info: ChunkInfo): StoredChunk? {
            val packed = LogFormat.packed(channel, info)
            val raw = try {
                LogFormat.unpacked(packed, info)
            } catch (_: Exception) {
                return null
            }
            val chunk = StoredChunk(info, packed, raw)
            chunk.walk()
            if (info.kind != LogFormat.DIAG) chunk.decode()
            // Its header promises more than there is, or the other way round.
            if (raw.size != info.rawLength || chunk.pieces.size < info.records || chunk.pieces.isEmpty()) return null
            chunk.rest = raw.size - chunk.pieces.last().until
            chunk.sum()
            return chunk
        }

        /** [Piece.hash] of a record not stored yet. */
        fun hash(record: LogRecord): Long = Body().hash(record)

        /** Of a chunk whose records can't be told, by its bytes. */
        fun hash(packed: ByteArray): Long = hash(-1, 0, packed, 0, packed.size)

        private fun hash(kind: Int, at: Long, bytes: ByteArray, from: Int, until: Int): Long {
            val crc = CRC32().apply { update(bytes, from, until - from) }.value
            var hash = ((crc shl 32) or (until - from).toLong()) * 31 + at * -0x61c8864680b583ebL + kind
            hash = (hash xor (hash ushr 31)) * -0x40a7b892e31b1a47L
            return hash xor (hash ushr 29)
        }
    }
}
