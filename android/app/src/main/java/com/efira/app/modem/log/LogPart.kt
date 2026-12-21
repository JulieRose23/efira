package com.efira.app.modem.log

import com.efira.app.modem.ModemJournal
import com.efira.app.modem.qc.L3Segments
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.CRC32

/**
 * The records of a log from [from] to [to] being made a log of their own ([LogCut.write]). Every chunk is read for
 * them: chunks overlap by up to seconds, and a mark put on a moment gone is stored with the records of when it was put.
 * A chunk all of whose records are in goes byte for byte.
 */
internal class LogPart(private val source: FileChannel, private val opened: OpenedLog, private val from: Long, private val to: Long) {
    /** What the part must hold, summed up from the log by the records' own times, apart from how it is written. */
    private val wanted = StoredChunk.Sum()

    /** Records of the part left out: told, not written. */
    private val lost = StoredChunk.Sum()
    private var lostCount = 0

    /** What the chunks copied whole hold, all of it, by their headers. */
    private val copied = HashMap<ByteBuffer, StoredChunk.Sum>()

    /** Unreadable chunks: in the part, at its edges, and all of the log's. */
    private var damaged = 0
    private var uncut = 0
    private var broken = 0
    private var unread = opened.size - opened.readTo

    val gaps: LogCut.Gaps get() = LogCut.Gaps(damaged, lostCount + uncut, broken, unread)

    /** Writes the part, [lead] ahead of it; [step] gets the packed length of each chunk done. */
    fun write(out: OutputStream, lead: List<LogRecord>, diag: Boolean, step: (Int) -> Unit) {
        out.write(LogFormat.headerFrom(source, from))
        val marks = Marks()
        val begun = Begun()
        var ahead = lead
        var first = Long.MAX_VALUE
        var last = Long.MIN_VALUE
        var lastInside = Long.MIN_VALUE
        each(opened.chunks, step) { number, info, chunk ->
            if (chunk == null) {
                aside(out, opened.chunks, number, from, to)
                return@each
            }
            val earlier = ArrayList<LogRecord>()
            val kept = BooleanArray(chunk.pieces.size)
            chunk.pieces.forEachIndexed { index, piece ->
                first = minOf(first, piece.at)
                last = maxOf(last, piece.at)
                val inside = piece.at in from..to
                if (inside) {
                    kept[index] = true
                    wanted.add(piece.hash)
                    lastInside = maxOf(lastInside, piece.at)
                }
                marks.on(piece.record, inside)
                (piece.record as? SignalRecord)?.let { signal ->
                    for (segment in begun.on(Begun.Segment(number, index, signal), inside)) {
                        if (segment.chunk == number) {
                            kept[segment.index] = true
                            wanted.add(chunk.pieces[segment.index].hash)
                        } else {
                            earlier += segment.signal
                        }
                    }
                }
            }
            unread += chunk.unread
            if (kept.any { it }) {
                add(out, (ahead + earlier).sortedBy { it.at })
                ahead = emptyList()
                put(out, chunk, kept, whole = info.codec != LogFormat.OPEN)
            }
        }
        if (lastInside == Long.MIN_VALUE) throw LogStore.EmptyLog()
        add(out, marks.takenBackLater().map { UnmarkRecord(maxOf(it, lastInside), it) })
        if (!diag) return
        // Raw DIAG runs on past the log's records.
        val start = if (from <= first) Long.MIN_VALUE else from
        val end = if (to >= last) Long.MAX_VALUE else to
        each(opened.diag, step) { number, _, chunk ->
            if (chunk == null) {
                aside(out, opened.diag, number, start, end)
                return@each
            }
            for (piece in chunk.pieces) if (piece.at in start..end) wanted.add(piece.hash)
            val kept = BooleanArray(chunk.pieces.size) { chunk.pieces[it].at in start..end }
            if (kept.any { it }) put(out, chunk, kept, whole = true)
        }
    }

    /**
     * Hands [chunks] to [use] in order, null for one whose records can't be told. The next few are unpacked on other
     * threads meanwhile: raw DIAG is hundreds of megabytes unpacked. [step] as in [write].
     */
    private fun each(chunks: List<ChunkInfo>, step: (Int) -> Unit, use: (Int, ChunkInfo, StoredChunk?) -> Unit) {
        val threads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, UNPACKING_THREADS)
        val unpacking = Executors.newFixedThreadPool(threads) { task -> Thread(task, "log-cut-unpack").apply { isDaemon = true } }
        try {
            val ahead = ArrayDeque<Future<StoredChunk?>>()
            var asked = 0
            chunks.forEachIndexed { number, info ->
                while (asked < chunks.size && asked <= number + threads) {
                    val next = chunks[asked++]
                    ahead += unpacking.submit<StoredChunk?> { read(source, next) }
                }
                val chunk = try {
                    ahead.removeFirst().get()
                } catch (failure: ExecutionException) {
                    throw failure.cause ?: failure
                }
                use(number, info, chunk)
                step(info.packedLength)
            }
        } finally {
            unpacking.shutdown()
        }
    }

    /** Null if the chunk's records can't be told. */
    private fun read(channel: FileChannel, info: ChunkInfo): StoredChunk? = StoredChunk.read(channel, info)?.takeUnless { it.foreign }

    /** Writes [chunk]'s records marked in [kept]: all of them, if it may go [whole], as they are. */
    private fun put(out: OutputStream, chunk: StoredChunk, kept: BooleanArray, whole: Boolean) {
        if (whole && kept.all { it }) {
            val same = chunk.whole()
            copied[ByteBuffer.wrap(LogFormat.chunkHeader(same))] = chunk.total()
            out.chunk(same)
            return
        }
        val cut = chunk.Cut()
        chunk.pieces.forEachIndexed { index, piece ->
            if (!kept[index]) {
                cut.drop(piece)
            } else if (!cut.keep(piece)) {
                lost.add(piece.hash)
                lostCount++
            }
        }
        cut.seal()?.let { out.chunk(it) }
    }

    /** Writes [records], which are not the log's own of this time, in a chunk. */
    private fun add(out: OutputStream, records: List<LogRecord>) {
        for (record in records) wanted.add(StoredChunk.hash(record))
        ChunkBuilder().apply { records.forEach(::put) }.seal()?.let { out.chunk(it.pack()) }
    }

    /**
     * An unreadable chunk, number [number] of [chunks]: one in the part goes as it is, one its edge is in can't be cut.
     */
    private fun aside(out: OutputStream, chunks: List<ChunkInfo>, number: Int, from: Long, to: Long) {
        broken++
        val info = chunks[number]
        val (first, last) = timeOf(chunks, number)
        if (last < from || first > to) return
        if (first < from || last > to) {
            uncut++
            return
        }
        val packed = LogFormat.packed(source, info)
        out.chunk(asIs(info, packed))
        wanted.add(StoredChunk.hash(packed))
        // A later version's own is whole for whoever can read it.
        if (StoredChunk.read(source, info) == null) damaged++
    }

    /** When an unreadable chunk was recorded: by its header if that fits between its neighbours, else by theirs. */
    private fun timeOf(chunks: List<ChunkInfo>, number: Int): Pair<Long, Long> {
        val own = chunks[number]
        val before = chunks.getOrNull(number - 1)?.lastAt
        val after = chunks.getOrNull(number + 1)?.firstAt
        val fits = own.firstAt <= own.lastAt && (before == null || own.firstAt >= before - OVERLAP_MS) && (after == null || own.lastAt <= after + OVERLAP_MS)
        if (fits || before == null && after == null) return own.firstAt to own.lastAt
        val near = listOfNotNull(before, after)
        return near.min() to near.max()
    }

    private fun asIs(info: ChunkInfo, packed: ByteArray) =
        PackedChunk(info.codec, info.dictionary, info.rawLength, packed, info.records, info.firstAt, info.lastAt, info.crc, info.kind)

    /**
     * Reads the part back: it must hold what the log does of its time, by the records' contents, and nothing else. A
     * chunk copied whole holds what it did in the log if its bytes and header are the same.
     */
    fun check(part: FileChannel, step: (Int, Long) -> Unit) {
        val made = LogFormat.open(part)
        val found = StoredChunk.Sum()
        for (info in made.chunks + made.diag) {
            val packed = LogFormat.packed(part, info)
            val known = copied[ByteBuffer.wrap(LogFormat.chunkHeader(asIs(info, packed)))]
            if (known != null && CRC32().apply { update(packed) }.value.toInt() == info.crc) {
                found += known
            } else {
                read(part, info)?.let { found += it.total() } ?: found.add(StoredChunk.hash(packed))
            }
            step(info.packedLength, made.size)
        }
        found += lost
        if (made.readTo != made.size || !found.same(wanted)) throw IOException("it does not match the log")
    }

    private fun OutputStream.chunk(chunk: PackedChunk) {
        write(LogFormat.chunkHeader(chunk))
        write(chunk.packed)
    }

    /** Which marks stand, after all of the log's records and after the part's alone. */
    private class Marks {
        private val log = HashMap<Long, Boolean>()
        private val part = HashMap<Long, Boolean>()

        fun on(record: LogRecord?, inside: Boolean) {
            val at = when {
                record is UnmarkRecord -> record.mark
                record is AppRecord && ModemJournal.SCRIPT_EVENT.matchEntire(record.text)?.groupValues?.get(1) == ModemJournal.MARK -> record.at
                else -> return
            }
            log[at] = record is AppRecord
            if (inside) part[at] = record is AppRecord
        }

        /** The part's marks that a record after its end takes back. */
        fun takenBackLater(): List<Long> = part.filter { (at, stands) -> stands && log[at] == false }.keys.sorted()
    }

    /**
     * Finds the segments from before the part of an RRC message that goes on in it ([L3Segments]): without them the
     * message would not be there.
     */
    private class Begun {
        /** A segment's record: number [index] in chunk number [chunk]. */
        class Segment(val chunk: Int, val index: Int, val signal: SignalRecord)

        private class Open(var number: Int, var at: Long, val outside: ArrayList<Segment> = ArrayList())

        private val open = HashMap<Int, Open>()

        /** Takes the log's next message; returns those from outside the part that it continues inside. */
        fun on(segment: Segment, inside: Boolean): List<Segment> {
            val raw = segment.signal.raw
            val number = L3Segments.numberOf(raw) ?: return emptyList()
            val key = (raw.sim shl 16) or raw.code
            var message = open[key]
            if (number == 0) {
                message = Open(0, raw.at).also { open[key] = it }
            } else {
                if (message == null || number != message.number + 1 || raw.at - message.at > L3Segments.WINDOW_MS) {
                    open.remove(key)
                    return emptyList()
                }
                message.number = number
                message.at = raw.at
            }
            if (!inside) {
                message.outside += segment
                return emptyList()
            }
            return message.outside.toList().also { message.outside.clear() }
        }
    }

    private companion object {
        /** Neighbouring chunks overlap by less: records are stamped up to seconds before what came first. */
        const val OVERLAP_MS = 60_000L

        /** Most threads unpacking chunks ahead. */
        const val UNPACKING_THREADS = 3
    }
}
