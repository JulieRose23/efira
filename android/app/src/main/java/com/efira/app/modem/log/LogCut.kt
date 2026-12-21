package com.efira.app.modem.log

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * A part of a log as a log of its own: the records whose own times are in it ([LogPart]). Every chunk is read; those
 * wholly inside are copied byte for byte, and only the ones at the part's edges (and an open end) are packed again, so
 * cutting an 8-hour log repacks a few hundred kilobytes. Ahead of them goes what the part needs from before its start:
 * [ModemSession.lead], and the first segments of a message that ends in it. A mark taken back after the part's end is
 * taken back in it too. Raw DIAG goes along, or not at all.
 */
object LogCut {
    /** What of the log a part lacks, or has unreadable. */
    class Gaps(
        /** Damaged chunks in the part: they went along as they are, but nothing reads them. */
        val damaged: Int = 0,
        /**
         * What was left out: damaged chunks the part's edge is in, and records of a later version that this one can't
         * take from the chunk the edge is in.
         */
        val lost: Int = 0,
        /** Chunks of the whole log that don't read, in the part or not. */
        val broken: Int = 0,
        /** Bytes at the log's end in which no records are found: after a damaged chunk header, or in a file cut short. */
        val unread: Long = 0,
    ) {
        /** The part has all the log says of its time, as far as can be told. */
        val whole: Boolean get() = damaged == 0 && lost == 0 && unread == 0L

        /** The log may be deleted for its part: nothing in it is unreadable. */
        val replaceable: Boolean get() = whole && broken == 0
    }

    /** Bytes the part is expected to take: its records and its raw DIAG. */
    class Size(val records: Long, val diag: Long)

    /**
     * Expected size of [opened]'s part [from]..[to]: each chunk's packed bytes in proportion to its time inside, the
     * open end's records as they will pack. A log still written has records after the file was read, up to [until];
     * they count at the rate of the rest.
     */
    fun estimate(opened: OpenedLog, from: Long, to: Long, until: Long? = null): Size {
        fun bytes(chunk: ChunkInfo): Double =
            if (chunk.codec == LogFormat.OPEN) chunk.packedLength * OPEN_PACKED else (LogFormat.CHUNK_HEADER + chunk.packedLength).toDouble()
        fun share(chunks: List<ChunkInfo>): Long {
            var sum = 0.0
            for (chunk in chunks) {
                val span = chunk.lastAt - chunk.firstAt
                val inside = minOf(to, chunk.lastAt) - maxOf(from, chunk.firstAt)
                if (inside < 0) continue
                sum += bytes(chunk) * (if (span <= 0) 1.0 else inside.toDouble() / span)
            }
            val first = chunks.minOfOrNull { it.firstAt }
            val last = chunks.maxOfOrNull { it.lastAt }
            if (until != null && first != null && last != null && until > last && last > first) {
                sum += chunks.sumOf(::bytes) / (last - first) * (minOf(to, until) - maxOf(from, last)).coerceAtLeast(0)
            }
            return sum.toLong()
        }
        return Size(share(opened.chunks), share(opened.diag))
    }

    /**
     * [estimate]'s [OpenedLog]: the open end too, as far as it reads while written ([LogFormat.open]); else the
     * sealed chunks alone.
     */
    fun chunksOf(file: File): OpenedLog? = runCatching { LogFormat.open(file) }.recoverCatching { LogFormat.open(file, openEnd = false) }.getOrNull()

    /**
     * Writes [source]'s part [from]..[to] into [target], [lead] first; with [diag], its raw DIAG too, and what runs on
     * past the log's records if the part reaches its end. Without [openEnd] the source's open end is left out (a log
     * being written: [ModemSession.checkpoint] sealed what came before). The part is read back and compared with the
     * log's records of that time. Blocking; [progress] 0…1 may throw to cancel. Throws [LogStore.EmptyLog] when the part
     * holds nothing; [target] is deleted on any failure.
     */
    fun write(
        source: File, target: File, from: Long, to: Long, lead: List<LogRecord>, diag: Boolean, openEnd: Boolean = true,
        progress: (Float) -> Unit = {},
    ): Gaps {
        try {
            RandomAccessFile(source, "r").use { input ->
                val opened = LogFormat.open(input.channel, openEnd)
                val part = LogPart(input.channel, opened, from, to)
                val total = (opened.chunks + if (diag) opened.diag else emptyList()).sumOf { it.packedLength.toLong() }.coerceAtLeast(1)
                var done = 0L
                FileOutputStream(target).use { file ->
                    val out = BufferedOutputStream(file, 256 * 1024)
                    part.write(out, lead, diag) {
                        done += it
                        progress(WRITING * done / total)
                    }
                    out.flush()
                    file.fd.sync()
                }
                done = 0
                RandomAccessFile(target, "r").use { made ->
                    part.check(made.channel) { length, size ->
                        done += length
                        progress(WRITING + (1 - WRITING) * done / size)
                    }
                }
                return part.gaps
            }
        } catch (failure: Throwable) {
            target.delete()
            throw failure
        }
    }

    /** The writing's share of the work; the rest is reading the part back, mostly without unpacking. */
    private const val WRITING = 0.95f

    /** As the log was written: raw DIAG is packed for speed. */
    internal const val DIAG_PRESET = 1

    /** Records pack to 7–10 % of their size (LZMA2, phone logs). */
    private const val OPEN_PACKED = 0.1
}
