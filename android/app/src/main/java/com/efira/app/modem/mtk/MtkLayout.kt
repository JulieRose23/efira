package com.efira.app.modem.mtk

import java.io.File

/**
 * A MediaTek modem's own description of its classic trace: md1_mdmlayout, an image from the modem's partition (the
 * helper restores it next to itself, readable by the app). Text, "###### VER 2.0 ######", in sections:
 * - `#OTA_INFO`: `NAME(id), OTA_MSG_OFFSET, n`: a trace record carrying an over-the-air message and the byte its
 *   message header starts at; `NAME(id), PARAM_k, offset, size`: its other fields;
 * - `#MSG_INFO`: `MSG_ID_NAME(id), field, offset, size`: an engineering (EM) message's fields, arrays per element
 *   (`cell_info[0].pci`), offsets from the primitive's start (its id is the u16 at 6, its source module at 0);
 * - `#GLOBAL_ID`: `PROTOCOL_SECTION__NAME(id)`: the channels an over-the-air message is identified by, numbered
 *   differently per modem build (NR SIB1 is 1317 on one, 1318 on a Dimensity 8400);
 * - `#PEER_INFO`: `MSG_ID_NAME(id), PEER_OFFSET, offset`: where data after an engineering message's parameters begins
 *   (a SIP message's text);
 * - `#SIM2_INFO`: the source modules serving the second SIM, one per line (all others are the first SIM's).
 * With the logging agent, engineering message offsets count from its record's start (type 0x13). A Helio A22
 * (MT6761, MOLY.LR12A) has 388 OTA kinds, 246 EM messages, 7.4 MB. Every modem build has its own, so offsets are
 * never guessed.
 */
class MtkLayout(
    /** Trace id → its name ("ERRC_SYS_SIB1_PEER"). */
    val ota: Map<Int, String>,
    private val messages: Map<Int, Message>,
    /** The source modules of the second SIM's protocol stack (EL1 753, ERRC 664 …). */
    private val sim2Modules: Set<Int> = emptySet(),
    /** Channel numbers → names without "PROTOCOL_SECTION__" (a number may have two). */
    val channels: Map<Int, Set<String>> = emptyMap(),
) {
    class Message(val name: String, val fields: Map<String, Field>) {
        /** The field as a signed little-endian number of its size; null if not in the layout or past [bytes]. */
        fun int(bytes: ByteArray, field: String): Int? {
            val f = fields[field] ?: return null
            if (f.offset + f.size > bytes.size || f.size !in 1..4) return null
            var v = 0L
            for (k in f.size - 1 downTo 0) v = (v shl 8) or (bytes[f.offset + k].toLong() and 0xFF)
            val bits = f.size * 8
            return (if (v >= 1L shl (bits - 1)) v - (1L shl bits) else v).toInt()
        }

        fun unsigned(bytes: ByteArray, field: String): Long? {
            val f = fields[field] ?: return null
            if (f.offset + f.size > bytes.size || f.size !in 1..4) return null
            var v = 0L
            for (k in f.size - 1 downTo 0) v = (v shl 8) or (bytes[f.offset + k].toLong() and 0xFF)
            return v
        }

        fun has(field: String): Boolean = field in fields
    }

    class Field(val offset: Int, val size: Int)

    fun message(id: Int): Message? = messages[id]

    fun idOf(name: String): Int? = messages.entries.firstOrNull { it.value.name == name }?.key

    /** 1 or 2: the SIM a source module (the u16 at 0 / 6 of a primitive or trace) serves. */
    fun simOf(module: Int): Int = if (module in sim2Modules) 2 else 1

    /** True if the layout says which modules are the second SIM's (an old one may not). */
    val knowsSims: Boolean get() = sim2Modules.isNotEmpty()

    companion object {
        /** The engineering messages whose fields the app reads (MSG_INFO has hundreds of thousands more lines). */
        val WANTED = MtkEm.STATE + MtkEm.EVENTS + MtkSignal.SIP_MESSAGE + MtkDebug.Ims.MESSAGES + MtkCall.SPEECH + MtkPlaces.MESSAGE + MtkGsm.MESSAGES + MtkWcdma.MESSAGES + MtkCdma.MESSAGES
        private const val CHANNEL = "PROTOCOL_SECTION__"

        fun parse(lines: Sequence<String>, wanted: Set<String> = WANTED): MtkLayout {
            val ota = HashMap<Int, String>()
            val fields = HashMap<Int, Pair<String, HashMap<String, Field>>>()
            val sim2 = HashSet<Int>()
            val channels = HashMap<Int, HashSet<String>>()
            var section = ""
            for (line in lines) {
                if (line.startsWith("#")) {
                    section = line.trim()
                    continue
                }
                if (section == "#SIM2_INFO") {
                    line.trim().toIntOrNull()?.let(sim2::add)
                    continue
                }
                if (section == "#GLOBAL_ID") {
                    val id = line.substringAfter('(', "").substringBefore(')').toIntOrNull() ?: continue
                    if (line.startsWith(CHANNEL)) channels.getOrPut(id) { HashSet() } += line.substringBefore('(').removePrefix(CHANNEL)
                    continue
                }
                // Of the ~90 000 lines, only the wanted messages' fields and the OTA kinds are parsed past their name.
                if (section != "#OTA_INFO" && section != "#MSG_INFO" && section != "#PEER_INFO") continue
                val open = line.indexOf('(')
                if (open <= 0) continue
                val name = line.substring(0, open)
                if (section != "#OTA_INFO" && name !in wanted) continue
                val close = line.indexOf(')', open + 1)
                if (close < 0) continue
                val id = line.substring(open + 1, close).toLongOrNull()?.toInt() ?: continue
                val parts = line.substring(close + 1).split(',').map { it.trim() }.filter { it.isNotEmpty() }
                when (section) {
                    "#OTA_INFO" -> if (parts.firstOrNull() == "OTA_MSG_OFFSET") ota[id] = name
                    "#MSG_INFO" -> if (parts.size >= 3) {
                        val offset = parts[1].toIntOrNull() ?: continue
                        val size = parts[2].toIntOrNull() ?: continue
                        fields.getOrPut(id) { name to HashMap() }.second[parts[0]] = Field(offset, size)
                    }
                    "#PEER_INFO" -> if (parts.size == 2 && parts[0] == "PEER_OFFSET") {
                        fields.getOrPut(id) { name to HashMap() }.second[parts[0]] = Field(parts[1].toIntOrNull() ?: continue, 0)
                    }
                }
            }
            return MtkLayout(ota, fields.mapValues { (_, value) -> Message(value.first, value.second) }, sim2, channels)
        }

        fun read(file: File): MtkLayout? = runCatching {
            file.bufferedReader(Charsets.ISO_8859_1).useLines { parse(it) }.takeIf { it.ota.isNotEmpty() }
        }.getOrNull()
    }
}
