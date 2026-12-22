package com.efira.app.modem.mtk

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * What the app takes from the modem's own database (MtkDatabaseFile): its NVRAM records (LIDs) and the numbers to read
 * them with.
 *
 * Names. A string reference is a u32: with bit 31 clear it is the file's own string (column family "sp": key the bucket,
 * value its strings one after another, NUL-ended; the string at byte `ref >> 14` of bucket `ref & 0x3FFF`); with bit 31
 * set it points into MediaTek's separate string database, which is not on the phone, and only its bucket tells anything:
 * MurmurHash64A of the name (seed 0xE17A1465) & 0x3FFF. So a known name can be checked against a reference but no name
 * read from one. The few names needed here are found that way, each confirmed by what else is known of it: an NVRAM
 * message by the fields its parameters have, the DHL command enum also names the connect command.
 *
 * Records. Column family "nvram", key "db_nvram": u32 count, then per LID (strings u32 length with the NUL, then the
 * bytes): name, u32 LID, u32 records, u16 version, u8 mark, u8, u8, name again, the record's typedef name; then u32 n
 * byte descriptions, each u32 byte offset, u32 n fields {u8 width, u8 position, name, note, u32 n (u32 value, label)}.
 * Older databases may lack the descriptions. Record sizes are not there: a read tells them.
 *
 * Types (column families type, enum, message, default): a type record is u8 flags, u32 word, u32 size, u32 align
 * (flags & 1: the same three for the PC), u32 type name ref, (not flags & 0x10) u32 name ref, (flags & 2) u32 comment
 * ref, then a u32 per array dimension (bits 4–7 of the word; flags & 4: a PC one after each). Word bit 25: an enum.
 * An enum: u8 size, u8 align, a type record, u32 n, n × (i32 value, u32 name ref). "default" names the enums of message,
 * module and SAP numbers; "message" maps a message number to its parameters' type record. "struct", key u8 'a' and the
 * struct's ref (a typedef leads to it): u8 flags, u32 size, u32 align, u32 0 (flags & 1: 12 bytes more for the PC), then
 * a type record per member, with u32 offset (flags & 8: the PC's) before its type name ref.
 */
class MtkDatabase(
    val lids: List<NvramLid>,
    /** How to read; null when the database lacks a needed number. */
    val protocol: MtkNvramProtocol?,
    /** Why [protocol] is null. */
    val missing: String? = null,
) {
    /** The fields the database describes in a record of [lid] (bit fields of some bytes); empty when it describes none. */
    fun fields(lid: NvramLid, bytes: ByteArray): List<NvramField> = lid.bits.flatMap { described ->
        described.fields.mapNotNull { field ->
            if (field.width !in 1..32 || described.offset + field.span > bytes.size) return@mapNotNull null
            val value = NvramBits.read(bytes, described.offset, field)
            // The database's labels repeat the value first ("1:A5/4 algorithm supported").
            val label = value.takeIf { it <= Int.MAX_VALUE }?.let { field.labels[it.toInt()] }?.removePrefix("$value:")?.trim().orEmpty()
            val bits = if (field.width == 1) "bit ${field.position}" else "bits ${field.position}–${field.position + field.width - 1}"
            NvramField(field.name, 0, described.offset, field.span, bits, "$value", field.note.trim(), label, field, value)
        }
    }

    /** Why no record can be read with this database, as shown; null when they can. */
    val unreadable: String? get() = if (protocol != null) null else "this modem's NVRAM can't be read: " + (missing ?: "no NVRAM messages in the modem's database")

    /** The modem's code for a refused read, as shown. */
    fun resultName(code: Int): String = "code $code"

    fun toJson(): JSONObject = JSONObject().apply {
        protocol?.let {
            put("protocol", JSONObject().put("inject", it.inject).put("moduleFilter", it.moduleFilter).put("sapFilter", it.sapFilter)
                .put("module", it.module).put("sap", it.sap).put("readRequest", json(it.readRequest)).put("readConfirm", json(it.readConfirm))
                .put("writeRequest", it.writeRequest?.let(::json)).put("writeConfirm", it.writeConfirm?.let(::json)))
        }
        missing?.let { put("missing", it) }
        put("lids", JSONArray().apply {
            for (lid in lids) put(JSONObject().put("name", lid.name).put("lid", lid.number).put("records", lid.records).put("struct", lid.struct ?: "")
                .put("version", lid.version).put("guarded", lid.guarded).put("bits", JSONArray().apply {
                    for (b in lid.bits) put(JSONObject().put("offset", b.offset).put("fields", JSONArray().apply {
                        for (f in b.fields) put(JSONObject().put("name", f.name).put("width", f.width).put("position", f.position).put("note", f.note)
                            .put("labels", JSONObject().apply { for ((v, l) in f.labels) put(v.toString(), l) }))
                    }))
                }))
        })
    }

    companion object {
        private const val CACHE_VERSION = 3

        /** The empty string's reference: its bucket's first string. */
        private const val NO_NAME = 0x3C3C
        private val WANTED = setOf("default", "enum", "type", "struct", "message", "sp", "nvram")

        private fun json(message: MtkNvramProtocol.Message): JSONObject {
            val fields = message.fields
            fun place(field: MtkInject.Field?) = field?.let { JSONArray().put(it.offset).put(it.size) }
            return JSONObject().put("number", message.number).put("size", fields.size).put("lid", place(fields.lid)).put("record", place(fields.record))
                .put("amount", place(fields.amount)).put("result", place(fields.result))
        }

        private fun message(json: JSONObject): MtkNvramProtocol.Message {
            fun place(name: String) = json.optJSONArray(name)?.let { MtkInject.Field(it.getInt(0), it.getInt(1)) }
            fun needed(name: String) = place(name) ?: throw IllegalArgumentException("no $name")
            return MtkNvramProtocol.Message(json.getInt("number"), MtkNvramProtocol.Fields(json.getInt("size"), needed("lid"), needed("record"), place("amount"), place("result")))
        }

        /**
         * The database of [file], from the app's own copy of what it found in it when the file is the same ([cache]),
         * else read anew (seconds: the file unpacks to ~50 MB) and kept there.
         */
        fun read(file: File, cache: File? = null): MtkDatabase {
            val digest = file.inputStream().use { input ->
                val sha = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    sha.update(buffer, 0, n)
                }
                sha.digest().joinToString("") { "%02x".format(it) }
            }
            if (cache != null && cache.isFile) {
                runCatching {
                    val json = JSONObject(cache.readText())
                    if (json.optString("sha") == digest && json.optInt("version") == CACHE_VERSION) return fromJson(json)
                }
            }
            val database = parse(MtkDatabaseFile.tables(file) { it in WANTED })
            if (cache != null) runCatching {
                cache.parentFile?.mkdirs()
                cache.writeText(database.toJson().put("sha", digest).put("version", CACHE_VERSION).toString())
            }
            return database
        }

        fun fromJson(json: JSONObject): MtkDatabase {
            val protocol = json.optJSONObject("protocol")?.let {
                MtkNvramProtocol(
                    it.getInt("inject"), it.getInt("moduleFilter"), it.getInt("sapFilter"), it.getInt("module"), it.getInt("sap"),
                    message(it.getJSONObject("readRequest")), message(it.getJSONObject("readConfirm")),
                    it.optJSONObject("writeRequest")?.let(::message), it.optJSONObject("writeConfirm")?.let(::message),
                )
            }
            val list = json.getJSONArray("lids")
            val lids = (0 until list.length()).map { k ->
                val o = list.getJSONObject(k)
                val bits = o.optJSONArray("bits") ?: JSONArray()
                NvramLid(
                    o.getString("name"), o.getInt("lid"), o.getInt("records"), o.optString("struct").ifEmpty { null }, o.optInt("version"), o.optBoolean("guarded"),
                    (0 until bits.length()).map { b ->
                        val d = bits.getJSONObject(b)
                        val fields = d.getJSONArray("fields")
                        NvramBits(d.getInt("offset"), (0 until fields.length()).map { f ->
                            val x = fields.getJSONObject(f)
                            val labels = x.optJSONObject("labels") ?: JSONObject()
                            NvramBits.Field(x.getString("name"), x.getInt("width"), x.getInt("position"), x.optString("note"), labels.keys().asSequence().associate { it.toInt() to labels.getString(it) })
                        })
                    },
                )
            }
            return MtkDatabase(lids, protocol, json.optString("missing").ifEmpty { null })
        }

        /** The database from its tables (MtkDatabaseFile.tables): the LIDs, and the numbers found for reading them. */
        fun parse(tables: Map<String, RocksTable>): MtkDatabase {
            val lids = tables["nvram"]?.get("db_nvram".toByteArray())?.let(::nvramTable).orEmpty().sortedBy { it.number }
            val names = Names(tables)
            var missing: String? = null
            fun <T> need(value: T?, what: String): T? {
                if (value == null && missing == null) missing = "no single $what in the modem's database"
                return value
            }
            val readRequest = need(names.message("MSG_ID_NVRAM_READ_REQ", amount = true), "MSG_ID_NVRAM_READ_REQ")
            val readConfirm = need(names.message("MSG_ID_NVRAM_READ_CNF", result = true), "MSG_ID_NVRAM_READ_CNF")
            // Writing is offered only where both are found; reading does not need them.
            val writeRequest = names.message("MSG_ID_NVRAM_WRITE_REQ")
            val writeConfirm = names.message("MSG_ID_NVRAM_WRITE_CNF", result = true)
            val module = need(names.item("db_module_type", "MOD_NVRAM"), "MOD_NVRAM")
            val sap = need(names.item("db_sap_type", "PS_NVRAM_SAP"), "PS_NVRAM_SAP")
            val commands = names.dhlCommands()
            val inject = need(commands?.get("DHL_CMD_INJECT_ILM"), "DHL_CMD_INJECT_ILM")
            val protocol = if (readRequest != null && readConfirm != null && module != null && sap != null && inject != null) {
                // Without the partial filter commands the modem's own filter decides (the phones' default lets NVRAM in).
                MtkNvramProtocol(
                    inject, commands?.get("DHL_CMD_SET_PARTIAL_PRIM_MOD_FILTER") ?: -1, commands?.get("DHL_CMD_SET_PARTIAL_PRIM_SAP_FILTER") ?: -1, module, sap,
                    readRequest, readConfirm, writeRequest?.takeIf { writeConfirm != null }, writeConfirm?.takeIf { writeRequest != null },
                )
            } else {
                null
            }
            return MtkDatabase(lids, protocol, if (protocol == null) missing else null)
        }

        /** The struct's size and members of a "struct" value [value]; IllegalArgumentException when it is laid out otherwise. */
        internal fun struct(value: ByteArray): Struct {
            val c = Cursor(value)
            val flags = c.u8()
            if (flags and 1.inv() != 0) throw IllegalArgumentException("a struct of kind $flags")
            val size = c.u32()
            repeat(if (flags and 1 != 0) 5 else 2) { c.u32() }
            val members = ArrayList<Member>()
            while (c.left > 0) c.typeRecord(true).let { members += Member(it.nameRef, it.offset, it.size) }
            return Struct(size, members)
        }

        /** The "db_nvram" table; without the byte descriptions if it does not parse with them. */
        internal fun nvramTable(value: ByteArray): List<NvramLid> =
            runCatching { nvramTable(value, described = true) }.getOrElse { nvramTable(value, described = false) }

        private fun nvramTable(value: ByteArray, described: Boolean): List<NvramLid> {
            val c = Cursor(value)
            val count = c.u32()
            if (count < 0 || count > 100_000) throw IllegalArgumentException("a table of $count")
            val out = ArrayList<NvramLid>(count)
            repeat(count) {
                c.string()
                val lid = c.u32()
                val records = c.u32()
                val version = c.u16()
                val mark = c.u8()
                c.u8()
                c.u8()
                val name = c.string()
                val struct = c.string()
                val bits = if (!described) emptyList() else List(c.count()) {
                    val offset = c.u32()
                    var position = 0
                    NvramBits(offset, List(c.count()) {
                        val width = c.u8()
                        c.u8()
                        val field = c.string()
                        val note = c.string()
                        val labels = List(c.count()) { c.u32() to c.string() }.toMap()
                        NvramBits.Field(field, width, position, note, labels).also { position += width }
                    })
                }
                out += NvramLid(name, lid, records, struct.ifEmpty { null }, version, mark != 0, bits)
            }
            if (c.left != 0) throw IllegalArgumentException("${c.left} bytes after the table")
            return out
        }

        /** MurmurHash64A (seed 0xE17A1465) of [name] & 0x3FFF: the bucket its reference has. */
        fun bucket(name: String): Int {
            val data = name.toByteArray(Charsets.ISO_8859_1)
            val m = -0x395B586CA42E166BL
            var h = 0xE17A1465L xor (data.size.toLong() * m)
            val blocks = data.size / 8
            for (i in 0 until blocks) {
                var k = 0L
                for (j in 0 until 8) k = k or ((data[8 * i + j].toLong() and 0xFF) shl (8 * j))
                k *= m
                k = k xor (k ushr 47)
                k *= m
                h = (h xor k) * m
            }
            val tail = data.size and 7
            if (tail != 0) {
                for (j in tail - 1 downTo 0) h = h xor ((data[8 * blocks + j].toLong() and 0xFF) shl (8 * j))
                h *= m
            }
            h = h xor (h ushr 47)
            h *= m
            h = h xor (h ushr 47)
            return (h and 0x3FFF).toInt()
        }
    }

    /** Looks names up as the header says. */
    private class Names(private val tables: Map<String, RocksTable>) {
        private val sp = tables["sp"]
        private val types = tables["type"]
        private val enums = tables["enum"]

        private val buckets = HashMap<Int, ByteArray?>()

        /** The file's own string of reference [ref], or null for another database's. */
        fun local(ref: Int): String? {
            if (ref < 0) return null
            val bucket = buckets.getOrPut(ref and 0x3FFF) { sp?.get(le(ref and 0x3FFF)) } ?: return null
            val at = ref ushr 14
            if (at >= bucket.size || (at > 0 && bucket[at - 1].toInt() != 0)) return null
            var end = at
            while (end < bucket.size && bucket[end].toInt() != 0) end++
            return String(bucket, at, end - at, Charsets.ISO_8859_1)
        }

        /**
         * Whether reference [ref] may be [name]: the bucket fits (both pools are bucketed by the same hash), and the
         * file's own string, where it has it, is the name.
         */
        fun may(ref: Int, name: String): Boolean = (ref and 0x3FFF) == bucket(name) && (ref < 0 || local(ref) == name)

        /** Items (value, name ref) of the enum [ref] names, itself or through a typedef. */
        fun enumItems(ref: Int): List<Pair<Int, Int>>? {
            enums?.get(le(ref))?.let { return enumValue(it) }
            val type = types?.get(le(ref))?.let { Cursor(it).typeRecord(false) } ?: return null
            if (type.word and 0x02000000 == 0) return null
            return enums?.get(le(type.typeRef))?.let(::enumValue)
        }

        private fun enumValue(value: ByteArray): List<Pair<Int, Int>> {
            val c = Cursor(value)
            c.u8()
            c.u8()
            c.typeRecord(false)
            return List(c.count()) { c.u32() to c.u32() }
        }

        /** The value of item [name] in the enum "default" names by [key], if one item alone may be it. */
        fun item(key: String, name: String): Int? {
            val enumRef = tables["default"]?.get(key.toByteArray())?.takeIf { it.size == 4 }?.let { Cursor(it).u32() } ?: return null
            val items = enumItems(enumRef) ?: return null
            // An item whose own string is the name settles it; else the other database's bucket must fit just one.
            items.firstOrNull { (_, ref) -> ref >= 0 && may(ref, name) }?.let { return it.first }
            return items.filter { (_, ref) -> ref < 0 && may(ref, name) }.singleOrNull()?.first
        }

        /** The members of the struct reference [ref] names, itself or through a typedef. */
        private fun struct(ref: Int): Struct? {
            val structs = tables["struct"] ?: return null
            fun named(ref: Int) = structs.get(byteArrayOf('a'.code.toByte()) + le(ref))
            val value = named(ref) ?: types?.get(le(ref))?.let { named(Cursor(it).typeRecord(false).typeRef) } ?: return null
            return runCatching { struct(value) }.getOrNull()
        }

        /**
         * An NVRAM message: the one whose name may be [name] and whose parameters have the fields its kind has, with their
         * header and access_id where every build has them ([amount]: a read request, [result]: a confirm).
         */
        fun message(name: String, amount: Boolean = false, result: Boolean = false): MtkNvramProtocol.Message? {
            val enumRef = tables["default"]?.get("db_message_type".toByteArray())?.takeIf { it.size == 4 }?.let { Cursor(it).u32() } ?: return null
            val messages = tables["message"] ?: return null
            return enumItems(enumRef).orEmpty().filter { (_, ref) -> may(ref, name) }.mapNotNull { (number, _) ->
                val struct = messages.get(le(number))?.let { struct(Cursor(it).typeRecord(false).typeRef) } ?: return@mapNotNull null
                fields(struct, amount, result)?.let { MtkNvramProtocol.Message(number, it) }
            }.singleOrNull()
        }

        private fun fields(struct: Struct, amount: Boolean, result: Boolean): MtkNvramProtocol.Fields? {
            fun field(name: String): MtkInject.Field? =
                struct.members.singleOrNull { may(it.name, name) }?.takeIf { it.size in 1..4 && it.offset >= 0 && it.offset + it.size <= struct.size }?.let { MtkInject.Field(it.offset, it.size) }
            fun at(name: String, offset: Int, size: Int) = field(name)?.let { it.offset == offset && it.size == size } == true
            if (struct.size !in 5..64 || !at("ref_count", 0, 1) || !at("msg_len", 2, 2) || !at("access_id", 4, 1)) return null
            return MtkNvramProtocol.Fields(
                struct.size, field("file_idx") ?: return null, field("para") ?: return null,
                if (amount) field("rec_amount") ?: return null else null, if (result) field("result") ?: return null else null,
            )
        }

        /**
         * The DHL command numbers: the enum of a typedef that may be named dhl_command_type and names both the inject
         * and the connect command (several typedefs share the name's bucket).
         */
        fun dhlCommands(): Map<String, Int>? {
            val wanted = listOf("DHL_CMD_INJECT_ILM", "DHL_CMD_ELT_CONNECT", "DHL_CMD_SET_PARTIAL_PRIM_MOD_FILTER", "DHL_CMD_SET_PARTIAL_PRIM_SAP_FILTER")
            val found = ArrayList<Map<String, Int>>()
            types?.forEach { key, value ->
                if (key.size != 4) return@forEach
                val ref = Cursor(key).u32()
                if (!may(ref, "dhl_command_type")) return@forEach
                val type = runCatching { Cursor(value).typeRecord(false) }.getOrNull() ?: return@forEach
                if (type.word and 0x02000000 == 0) return@forEach
                val items = enums?.get(le(type.typeRef))?.let(::enumValue) ?: return@forEach
                val named = wanted.mapNotNull { name -> items.filter { may(it.second, name) }.singleOrNull()?.let { name to it.first } }.toMap()
                if ("DHL_CMD_INJECT_ILM" in named && "DHL_CMD_ELT_CONNECT" in named) found += named
            }
            return found.singleOrNull()
        }

        private fun le(v: Int): ByteArray = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
    }

    /** A type record's target word, size and type name reference; a member's own name reference and offset. */
    private class TypeRecord(val word: Int, val size: Int, val typeRef: Int, val nameRef: Int, val offset: Int)

    /** A struct's member: its name's reference ("" where it has none), byte offset and size. */
    internal class Member(val name: Int, val offset: Int, val size: Int)

    internal class Struct(val size: Int, val members: List<Member>)

    private class Cursor(private val b: ByteArray) {
        private var at = 0
        val left: Int get() = b.size - at

        fun u8(): Int {
            if (at >= b.size) throw IllegalArgumentException("cut short")
            return b[at++].toInt() and 0xFF
        }

        fun u16(): Int = u8() or (u8() shl 8)
        fun u32(): Int = u16() or (u16() shl 16)

        /** A count before items: never more than the bytes left could hold. */
        fun count(): Int = u32().also { if (it < 0 || it > left) throw IllegalArgumentException("a count of $it") }

        fun string(): String {
            val n = u32()
            if (n < 0 || n > left) throw IllegalArgumentException("a string of $n")
            var end = at + n
            while (end > at && b[end - 1].toInt() == 0) end--
            return String(b, at, end - at, Charsets.ISO_8859_1).also { at += n }
        }

        /** A type record (member records also carry offsets: [member]). */
        fun typeRecord(member: Boolean): TypeRecord {
            val flags = u8()
            val word = u32()
            val size = u32()
            u32()
            if (flags and 1 != 0) repeat(3) { u32() }
            var offset = 0
            if (member) {
                offset = u32()
                if (flags and 8 != 0) u32()
            }
            val typeRef = u32()
            val nameRef = if (flags and 0x10 == 0) u32() else NO_NAME
            if (flags and 2 != 0) u32()
            repeat((word ushr 4) and 15) {
                u32()
                if (flags and 4 != 0) u32()
            }
            return TypeRecord(word, size, typeRef, nameRef, offset)
        }
    }
}
