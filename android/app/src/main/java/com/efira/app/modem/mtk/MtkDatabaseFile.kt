package com.efira.app.modem.mtk

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * A MediaTek modem's database file (an `.EDB` image from the modem's partition: what its own logger copies next to a
 * log as MDDB_*.EDB). A "CATD" container: a "HEAD" record, then "DATA" records of 24 bytes — tag, u32 id, u32 offset,
 * u32 length, u32 unpacked length, u32 packing — of which id 0x49 holds the database proper: LZMA ("alone" layout
 * without its 8-byte size, ending with the end marker), unpacking to the files of a RocksDB store one after another,
 * each `u64 length (name included), name, NUL, bytes`. Its tables (`*.sst`, block-based, blocks unpacked) each belong
 * to one column family: nvram, struct, type, enum, message, sap, sp (the strings), file …
 */
object MtkDatabaseFile {
    private const val DATA_ID = 0x49

    class Malformed(message: String) : IOException(message)

    /**
     * The tables of [file] whose column family [wanted] takes, by family name. Files are read one at a time; the others
     * are dropped as soon as their family is known.
     */
    fun tables(file: File, wanted: (String) -> Boolean): Map<String, RocksTable> = file.inputStream().buffered(1 shl 16).use { tables(it, wanted) }

    fun tables(input: InputStream, wanted: (String) -> Boolean): Map<String, RocksTable> {
        val packed = data(input)
        val found = HashMap<String, RocksTable>()
        val stream = DataInputStream(packed)
        while (true) {
            val length = try { readU64(stream) } catch (_: EOFException) { break }
            if (length < 9 || length > Int.MAX_VALUE) throw Malformed("a file of $length bytes")
            val name = StringBuilder()
            while (true) {
                val c = stream.readUnsignedByte()
                if (c == 0) break
                name.append(c.toChar())
                if (name.length > 255) throw Malformed("a file name without its end")
            }
            val bytes = ByteArray((length - 8 - name.length - 1).toInt())
            stream.readFully(bytes)
            if (!name.endsWith(".sst")) continue
            val table = RocksTable(bytes)
            val family = table.family ?: continue
            if (wanted(family)) found[family] = table
        }
        return found
    }

    /** The unpacked database: the container's DATA record [DATA_ID], read past everything before it. */
    private fun data(input: InputStream): InputStream {
        val head = ByteArray(16 * 1024)
        val read = fill(input, head, head.size)
        if (read < 0x40 || String(head, 0, 4, Charsets.ISO_8859_1) != "CATD") throw Malformed("not a modem database")
        var at = 4
        var record: IntArray? = null
        while (at + 24 <= read) {
            if (head[at] == 'D'.code.toByte() && String(head, at, 4, Charsets.ISO_8859_1) == "DATA") {
                val id = u32(head, at + 4)
                if (id == DATA_ID) { record = intArrayOf(u32(head, at + 8), u32(head, at + 12), u32(head, at + 16)); break }
                at += 24
            } else {
                at++
            }
        }
        val (offset, length, unpacked) = record ?: throw Malformed("no database in the file")
        if (offset < 0) throw Malformed("data at $offset")
        // The data may begin within what was read for the header (a modem's database: at 0x5E).
        val source: InputStream = if (offset < read) {
            java.io.SequenceInputStream(java.io.ByteArrayInputStream(head, offset, read - offset), input)
        } else {
            var skip = (offset - read).toLong()
            while (skip > 0) {
                val n = input.skip(skip)
                if (n <= 0) { if (input.read() < 0) throw Malformed("cut short") else skip-- } else skip -= n
            }
            input
        }
        val props = ByteArray(5)
        if (fill(source, props, 5) != 5) throw Malformed("cut short")
        val dictionary = u32(props, 1)
        val bounded = BoundedInput(source, length.toLong() - 5)
        // The stream ends with the end marker: given the unpacked size as well, the decoder takes the marker for corrupt data.
        if (unpacked == 0) throw Malformed("an empty database")
        return org.tukaani.xz.LZMAInputStream(bounded, -1, props[0], dictionary).buffered(1 shl 16)
    }

    /** Reads up to [count] bytes into [into]; fewer only at the stream's end. */
    private fun fill(input: InputStream, into: ByteArray, count: Int): Int {
        var got = 0
        while (got < count) {
            val n = input.read(into, got, count - got)
            if (n < 0) break
            got += n
        }
        return got
    }

    private fun readU64(stream: DataInputStream): Long {
        var v = 0L
        for (k in 0 until 8) v = v or (stream.readUnsignedByte().toLong() shl (8 * k))
        return v
    }

    internal fun u32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or (b[at + 3].toInt() shl 24)

    private class BoundedInput(private val inner: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int {
            if (left <= 0) return -1
            val c = inner.read()
            if (c >= 0) left--
            return c
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = inner.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
    }
}

/**
 * One RocksDB table file (block-based, format 2 or later, blocks without packing — as the modem databases have them).
 * The footer's last 53 bytes hold the meta-index and index handles; the meta-index names the properties block, whose
 * "rocksdb.column.family.name" says the family. Keys in the data blocks are internal keys: the user key and 8 bytes of
 * sequence and type, cut off here.
 */
class RocksTable(private val bytes: ByteArray) {
    private val version: Int
    private val index: Handle
    private val properties: Map<String, ByteArray>

    private class Handle(val offset: Int, val size: Int)

    init {
        if (bytes.size < 53) throw MtkDatabaseFile.Malformed("a table of ${bytes.size} bytes")
        val footer = bytes.size - 53
        var at = footer + 1
        val meta = readHandle(at).also { at = it.second }.first
        index = readHandle(at).first
        version = MtkDatabaseFile.u32(bytes, footer + 41)
        val metaEntries = HashMap<String, ByteArray>()
        block(meta, values = true) { key, value -> metaEntries[String(key, Charsets.ISO_8859_1)] = value }
        val props = HashMap<String, ByteArray>()
        metaEntries["rocksdb.properties"]?.let { handle ->
            val (h, _) = readHandle(handle, 0)
            block(h, values = true) { key, value -> props[String(key, Charsets.ISO_8859_1)] = value }
        }
        properties = props
    }

    /** The table's column family, if it names one. */
    val family: String? get() = properties["rocksdb.column.family.name"]?.let { String(it, Charsets.ISO_8859_1) }

    /** Every entry in key order: [action] gets the user key and the value (fresh arrays). */
    fun forEach(action: (ByteArray, ByteArray) -> Unit) {
        for (h in dataBlocks()) block(h, values = true) { key, value -> action(key.copyOf(maxOf(0, key.size - 8)), value) }
    }

    /** The value of user key [key], or null. */
    fun get(key: ByteArray): ByteArray? {
        var found: ByteArray? = null
        for (h in dataBlocks()) {
            block(h, values = true) { k, v -> if (found == null && k.size == key.size + 8 && k.copyOf(key.size).contentEquals(key)) found = v }
            if (found != null) break
        }
        return found
    }

    private fun dataBlocks(): List<Handle> {
        val out = ArrayList<Handle>()
        // From format 4 on, index entries after the first of a restart interval keep only a size delta.
        val deltas = version >= 4
        var prev: Handle? = null
        val (start, end) = entriesRange(index)
        var at = start
        while (at < end) {
            val (shared, a1) = varint(at)
            val (unshared, a2) = varint(a1)
            at = a2
            if (!deltas) at = varint(at).second
            at += unshared.toInt()
            if (deltas && shared != 0L && prev != null) {
                val (zig, next) = varint(at)
                at = next
                val delta = (zig ushr 1) xor -(zig and 1)
                prev = Handle(prev.offset + prev.size + 5, (prev.size + delta).toInt())
            } else {
                val (h, next) = readHandle(at)
                at = next
                prev = h
            }
            out += prev
        }
        return out
    }

    /**
     * Where a block's entries lie: before its restart offsets (u32 each) and their count; a count with bit 31 set has a
     * hash index between them: its buckets (a byte each) and their u16 count.
     */
    private fun entriesRange(h: Handle): Pair<Int, Int> {
        val packed = MtkDatabaseFile.u32(bytes, h.offset + h.size - 4)
        val restarts = packed and 0x7FFFFFFF
        val hashed = if (packed < 0) 2 + ((bytes[h.offset + h.size - 6].toInt() and 0xFF) or ((bytes[h.offset + h.size - 5].toInt() and 0xFF) shl 8)) else 0
        return h.offset to (h.offset + h.size - 4 - hashed - 4 * restarts)
    }

    private fun block(h: Handle, values: Boolean, action: (ByteArray, ByteArray) -> Unit) {
        if (h.offset < 0 || h.size < 4 || h.offset + h.size + 1 > bytes.size) throw MtkDatabaseFile.Malformed("a block outside the table")
        if (bytes[h.offset + h.size].toInt() != 0) throw MtkDatabaseFile.Malformed("a packed block")
        val (start, end) = entriesRange(h)
        var at = start
        var key = ByteArray(0)
        while (at < end) {
            val (shared, a1) = varint(at)
            val (unshared, a2) = varint(a1)
            val (length, a3) = if (values) varint(a2) else 0L to a2
            at = a3
            val next = ByteArray(shared.toInt() + unshared.toInt())
            System.arraycopy(key, 0, next, 0, shared.toInt())
            System.arraycopy(bytes, at, next, shared.toInt(), unshared.toInt())
            at += unshared.toInt()
            key = next
            val value = bytes.copyOfRange(at, at + length.toInt())
            at += length.toInt()
            action(key, value)
        }
    }

    private fun readHandle(at: Int): Pair<Handle, Int> {
        val (offset, a1) = varint(at)
        val (size, a2) = varint(a1)
        return Handle(offset.toInt(), size.toInt()) to a2
    }

    private fun readHandle(b: ByteArray, at: Int): Pair<Handle, Int> {
        val (offset, a1) = varint(b, at)
        val (size, a2) = varint(b, a1)
        return Handle(offset.toInt(), size.toInt()) to a2
    }

    private fun varint(at: Int): Pair<Long, Int> = varint(bytes, at)

    private fun varint(b: ByteArray, start: Int): Pair<Long, Int> {
        var at = start
        var v = 0L
        var shift = 0
        while (true) {
            val c = b[at++].toInt() and 0xFF
            v = v or ((c and 0x7F).toLong() shl shift)
            if (c < 0x80) return v to at
            shift += 7
            if (shift > 63) throw MtkDatabaseFile.Malformed("a varint without its end")
        }
    }
}
