package com.efira.app.modem.sec

import android.content.Context
import android.os.Build
import android.os.Process
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.qc.RootShell
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** A Shannon NV item as the modem returns it: its elements, each a few bytes (numbers little-endian). */
class NvValue(val name: String, val elements: List<ByteArray>)

/** A value to write: element [index] of NV [name]. */
class NvWrite(val name: String, val index: Int, val value: ByteArray)

/** An NV element the app changed: its value before the app's first write, and now. */
class NvChange(val firmware: String, val name: String, val index: Int, val original: ByteArray, val current: ByteArray, val at: Long)

/**
 * Outcome of a write: elements the modem refused or read back differently (as name[index]), items the firmware lacks,
 * and how many elements read back as written. [intercepted]: something failed while another modem diagnostic app was
 * running and may have taken the replies.
 */
class NvWriteResult(val failed: List<String>, val absent: List<String>, val confirmed: Int = 0, val intercepted: Boolean = false) {
    val ok: Boolean get() = failed.isEmpty()
}

/**
 * NV items of a Shannon modem (root; Pixel 6 and later), read and written by name with the firmware's AT commands
 * `AT+GOOGGETNV="name"` and `AT+GOOGSETNV="name",index,"bytes"` over `/dev/umts_router`. The modem stores a written
 * value in its NV file (`/mnt/vendor/efs/nv_normal.bin`) at once but reads most items only at start, so a change
 * applies after a modem restart.
 *
 * The firmware has no command that lists names. They come from `modem.bin`'s strings: a table of every NV name between
 * two source paths (`../…`), the stretch with the most name-like strings (the longest ones are binary noise), plus the
 * LTE capability names (`UECAPA_…`, `DS_…`) kept elsewhere; ~55 800 on an Exynos 5400, nearly all of which answer.
 *
 * Every element the app writes is journaled ([changes]) with its value before the app's first write, so it can be
 * restored.
 */
class ShannonNv(private val context: Context) {
    private val dir: File get() = File(context.filesDir, "shannon_nv").apply { mkdirs() }
    private val journal: File get() = File(dir, "changes.json")

    /** The modem firmware these names and changes belong to. */
    val firmware: String get() = Build.getRadioVersion()?.takeIf { it.isNotBlank() } ?: "unknown"

    @Volatile
    private var names: List<String>? = null

    /** NV names this firmware reported missing when read; left out of the name list. */
    private val absentFile: File get() = File(dir, "absent2-${safe(firmware)}.txt")

    /**
     * All NV names of this firmware, sorted (a leading "!" ignored); read from `modem.bin` once and cached on the
     * phone. Empty if the firmware can't be found.
     */
    fun names(): List<String> {
        names?.let { return it }
        val kept = File(dir, "names-v$NAMES_VERSION-${safe(firmware)}.txt")
        val list = if (kept.isFile && kept.length() > 0) {
            kept.readLines()
        } else {
            val read = readNames()
            if (read.isNotEmpty()) kept.writeText(read.joinToString("\n"))
            read
        }
        val absent = absentFile.takeIf { it.isFile }?.readLines()?.toHashSet().orEmpty()
        return list.filter { it !in absent }.also { names = it }
    }

    private fun readNames(): List<String> {
        val out = File(context.cacheDir, "nv_strings.txt")
        out.delete()
        val uid = Process.myUid()
        // Pixel 9 and later have the image as a file; earlier ones in the active slot's modem partition.
        val script = "f=/mnt/vendor/modem_img/images/default/modem.bin; [ -f \$f ] || f=/dev/block/by-name/modem\$(getprop ro.boot.slot_suffix); " +
            "[ -e \$f ] || exit 3; strings -n 4 \$f > '${out.absolutePath}' && chown $uid:$uid '${out.absolutePath}'"
        val result = RootShell.run(script, 120_000) ?: throw IOException("root did not answer")
        if (result.code == 3) return emptyList()
        if (result.code != 0 || !out.isFile) throw IOException("the modem firmware could not be read")
        return try {
            out.bufferedReader().use { nameTable(it.lineSequence()) }
        } finally {
            out.delete()
        }
    }

    /** Checks for a diagnostic app known to share the modem's AT channel ([atChannelSharers]). */
    fun interceptorRunning(): Boolean =
        atChannelSharers.isNotEmpty() && RootShell.run("pidof ${atChannelSharers.joinToString(" ")}")?.out?.isNotBlank() == true

    /** Items read at once by [ahead], for the reads after it; a write reads them back. */
    private var known: Map<String, NvValue?> = emptyMap()

    /**
     * Reads [list] in one go, so that [read] of any of them answers at once until [forget], which the caller sees to
     * where the modem changes them by itself.
     */
    @Synchronized
    fun ahead(list: List<String>) {
        known = known - list.toSet()
        known = known + read(list)
    }

    /**
     * [ahead] on a thread of its own, for a caller with something else to do meanwhile. Reads and writes asked for after
     * this wait for it; when it fails they ask the modem themselves.
     */
    fun aheadMeanwhile(list: List<String>) {
        val holds = java.util.concurrent.CountDownLatch(1)
        kotlin.concurrent.thread(name = "nv-ahead", isDaemon = true) {
            synchronized(this) {
                holds.countDown()
                try {
                    ahead(list)
                } catch (_: Exception) {
                    // Whoever needs an item gets the failure.
                }
            }
        }
        holds.await()
    }

    /** Whether [name] is among the items read by [ahead]. */
    @Synchronized
    fun knows(name: String): Boolean {
        dropChanged()
        return name in known
    }

    @Synchronized
    fun forget() {
        known = emptyMap()
    }

    /** Items forgotten since [known] was used last. */
    private val changed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** [forget] for [names] only. Does not wait for a read under way ([aheadMeanwhile]): what it brings of them is dropped. */
    fun forget(names: Collection<String>) {
        changed += names
    }

    private fun dropChanged() {
        if (changed.isEmpty()) return
        val names = changed.toSet()
        known = known - names
        changed -= names
    }

    /** Reads [list] (null: no such NV on this firmware, or no answer). */
    @Synchronized
    fun read(list: List<String>): Map<String, NvValue?> {
        val usable = list.filter(::usable).distinct()
        if (usable.isEmpty()) return emptyMap()
        dropChanged()
        val held = usable.filter { it in known }.associateWith { known[it] }
        return if (held.size == usable.size) held else held + ask(usable - held.keys)
    }

    private fun ask(usable: List<String>): Map<String, NvValue?> {
        val commands = usable.map(::readCommand)
        fun outOfStep(answers: List<Answer?>) = usable.indices.any { answers.getOrNull(it)?.ofAnother(usable[it]) == true }
        var answers = at(commands)
        // An answer left over by another reader of the channel moves every later one by a command: ask again.
        if (outOfStep(answers)) answers = at(commands)
        val inStep = !outOfStep(answers)
        if (!inStep) ModemJournal.add("NV: the modem's answers are out of step with the questions")
        val out = LinkedHashMap<String, NvValue?>()
        val absent = ArrayList<String>()
        usable.forEachIndexed { i, name ->
            val answer = answers.getOrNull(i)
            out[name] = answer?.value(name)
            // "Invalid NV" names no item, so out of step it may be another's.
            if (inStep && answer != null && answer.missing) absent += name
        }
        if (absent.isNotEmpty()) {
            val known = absentFile.takeIf { it.isFile }?.readLines()?.toHashSet().orEmpty()
            absent.filter { it !in known }.takeIf { it.isNotEmpty() }?.let { absentFile.appendText(it.joinToString("\n", postfix = "\n")) }
            names = names?.filter { it !in absent }
        }
        return out
    }

    /**
     * Writes [writes] (each element keeps its width), journaling the previous values, and reads them back. With
     * [requireAll], every element must be writable up front and a failed command stops the rest. If a write fails, a
     * process sharing the AT channel may have taken the reply.
     */
    @Synchronized
    fun write(writes: List<NvWrite>, requireAll: Boolean = false): NvWriteResult {
        val before = read(writes.map { it.name })
        val ahead = writes.map { it.name }.filter { it in known }
        known = known - ahead.toSet()
        val failed = ArrayList<String>()
        val absent = ArrayList<String>()
        val doing = ArrayList<NvWrite>()
        for (write in writes) {
            val old = before[write.name]?.elements?.getOrNull(write.index)
            when {
                before[write.name] == null -> absent += write.name
                old == null -> failed += "${write.name}[${write.index}]"
                old.size != write.value.size -> failed += "${write.name}[${write.index}]"
                old.contentEquals(write.value) -> Unit
                else -> doing += write
            }
        }
        if (requireAll && (failed.isNotEmpty() || absent.isNotEmpty())) return NvWriteResult(failed + absent.distinct(), absent)
        if (doing.isEmpty()) return NvWriteResult(failed, absent)
        val changes = loadJournal()
        for (write in doing) {
            val key = key(write.name, write.index)
            if (changes[key] == null) {
                changes[key] = NvChange(firmware, write.name, write.index, before.getValue(write.name)!!.elements[write.index], write.value, System.currentTimeMillis())
            }
        }
        saveJournal(changes)
        // Read back in the same shell, as each costs its start.
        val names = doing.map { it.name }.distinct()
        val answers = at(doing.map { "AT+GOOGSETNV=\"${it.name}\",${it.index},\"${hex(it.value)}\"" } + names.map(::readCommand), stopOnFailure = requireAll)
        doing.forEachIndexed { i, write -> if (answers.getOrNull(i)?.ok != true) failed += "${write.name}[${write.index}]" }
        // Sync the journal with what the modem holds now; an element back at its original value leaves it.
        val back = names.indices.map { answers.getOrNull(doing.size + it) }
        val whole = names.indices.all { back[it]?.value(names[it]) != null }
        val after = if (whole) names.indices.associate { names[it] to back[it]?.value(names[it]) } else read(names)
        var confirmed = 0
        for (write in doing) {
            val label = "${write.name}[${write.index}]"
            val held = after[write.name]?.elements?.getOrNull(write.index)
            if (held != null && held.contentEquals(write.value)) confirmed++ else if (label !in failed) failed += label
        }
        known = known + after.filterKeys { it in ahead }
        for (write in doing) {
            val key = key(write.name, write.index)
            val now = after[write.name]?.elements?.getOrNull(write.index) ?: continue
            val change = changes[key] ?: continue
            changes[key] = if (now.contentEquals(change.original)) null else NvChange(firmware, change.name, change.index, change.original, now, System.currentTimeMillis())
        }
        saveJournal(changes)
        return NvWriteResult(failed, absent, confirmed, failed.isNotEmpty() && interceptorRunning())
    }

    /**
     * Restarts the modem with the firmware's own command `AT+GOOGCPRESET` (the phone stays up; it reads its NV again
     * as it starts, about 15 s on an Exynos 5400). True when the modem took the command.
     */
    @Synchronized
    fun resetModem(): Boolean = at(listOf("AT+GOOGCPRESET"), waitSeconds = 5).firstOrNull()?.ok == true

    /** Cycles the radio through flight mode (`AT+CFUN=4`) and back online (`AT+CFUN=1`). True when both answered OK. */
    @Synchronized
    fun cycleRadio(): Boolean {
        val off = at(listOf("AT+CFUN=4"), waitSeconds = 5).firstOrNull()?.ok == true
        var on = false
        try {
            if (off) Thread.sleep(2_000)
        } finally {
            on = at(listOf("AT+CFUN=1"), waitSeconds = 10).firstOrNull()?.ok == true
            if (!on) ModemJournal.add("Radio off/on: AT+CFUN=1 did not answer OK")
        }
        return off && on
    }

    /** What the app changed on this firmware, newest first. */
    fun changes(): List<NvChange> = loadJournal().values.filterNotNull().filter { it.firmware == firmware }.sortedByDescending { it.at }

    /** Restores [list] to their values before the app's first write. */
    fun restore(list: List<NvChange>): NvWriteResult = write(list.map { NvWrite(it.name, it.index, it.original) })

    /** The original value of an element the app changed, or null. */
    fun original(name: String, index: Int): ByteArray? = loadJournal()[key(name, index)]?.original

    private fun key(name: String, index: Int) = "$firmware|$name|$index"

    private fun loadJournal(): LinkedHashMap<String, NvChange?> {
        val out = LinkedHashMap<String, NvChange?>()
        val text = journal.takeIf { it.isFile }?.readText() ?: return out
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return out
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val change = NvChange(
                o.optString("firmware"), o.optString("name"), o.optInt("index"),
                unhex(o.optString("original")) ?: continue, unhex(o.optString("current")) ?: continue, o.optLong("at"),
            )
            out["${change.firmware}|${change.name}|${change.index}"] = change
        }
        return out
    }

    private fun saveJournal(changes: Map<String, NvChange?>) {
        val array = JSONArray()
        for (change in changes.values.filterNotNull()) {
            array.put(
                JSONObject().put("firmware", change.firmware).put("name", change.name).put("index", change.index)
                    .put("original", hex(change.original)).put("current", hex(change.current)).put("at", change.at),
            )
        }
        val part = File(dir, journal.name + ".part")
        part.writeText(array.toString(1))
        if (!part.renameTo(journal)) part.delete()
    }

    /** One AT command's answer: its lines up to OK or ERROR. */
    class Answer(val lines: List<String>) {
        val ok: Boolean get() = lines.any { it.startsWith("OK") }

        /** The firmware has no NV of this name. */
        val missing: Boolean get() = !ok && lines.any { it.contains("Invalid NV", ignoreCase = true) }

        /** The answer holds another item's value than [name]'s: the channel is out of step. */
        fun ofAnother(name: String): Boolean = lines.any { it.startsWith("+GOOGGETNV: \"") && !it.startsWith("+GOOGGETNV: \"$name\",") }

        /** The value of [name]; null without one, a bare OK included (not an item that is empty). */
        fun value(name: String): NvValue? {
            if (!ok) return null
            val elements = sortedMapOf<Int, ByteArray>()
            val prefix = "+GOOGGETNV: \"$name\","
            for (line in lines) {
                if (!line.startsWith(prefix)) continue
                val rest = line.substring(prefix.length)
                val comma = rest.indexOf(',')
                if (comma < 0) continue
                val index = rest.substring(0, comma).toIntOrNull() ?: continue
                elements[index] = unhex(rest.substring(comma + 1).trim().removeSurrounding("\"")) ?: continue
            }
            return if (elements.isEmpty()) null else NvValue(name, elements.values.toList())
        }
    }

    /**
     * Scans for networks with the modem's own search (`AT+COPS=?`). Takes up to a few minutes, with the radio busy
     * meanwhile.
     */
    @Synchronized
    fun scanNetworks(): com.efira.app.modem.qc.NetworkScanResult {
        val answer = at(listOf("AT+COPS=?"), waitSeconds = SCAN_WAIT_S).firstOrNull() ?: throw IOException("the modem did not answer the search")
        if (!answer.ok) throw IOException(answer.lines.lastOrNull { it.isNotBlank() } ?: "the modem did not finish the search")
        return com.efira.app.modem.qc.NetworkScanResult(cops(answer.lines), 0)
    }

    /** Sends [commands] in one root shell, reading each answer up to OK or ERROR ([waitSeconds] at most per line). */
    private fun at(commands: List<String>, waitSeconds: Int = 3, stopOnFailure: Boolean = false): List<Answer?> {
        val script = File(context.cacheDir, "nv_at.sh")
        script.writeText(AT_SCRIPT)
        val input = File(context.cacheDir, "nv_at_in.txt")
        input.writeText(commands.joinToString("\n", postfix = "\n"))
        val result = RootShell.run(
            "sh '${script.absolutePath}' '${input.absolutePath}' $waitSeconds ${if (stopOnFailure) 1 else 0}",
            15_000L + commands.size * (500L + (waitSeconds - 3) * 1000L),
        )
            ?: throw IOException("root did not answer")
        input.delete()
        return answers(result.out, commands.size)
    }

    companion object {
        /**
         * True on a Pixel: the NV commands (`AT+GOOGGETNV`), the combination files and the carrier configuration pack
         * are Google firmware; a Samsung phone's Exynos modem has none of them.
         */
        val pixel: Boolean get() = Build.MANUFACTURER.equals("Google", ignoreCase = true)

        @Volatile
        private var shared: ShannonNv? = null

        /** The app's one instance: its reads and writes take turns on the AT channel and share the journal. */
        fun of(context: Context): ShannonNv =
            shared ?: synchronized(this) { shared ?: ShannonNv(context.applicationContext).also { shared = it } }

        /**
         * The AT channel in one shell: opens `/dev/umts_router` once for both directions, sends each command of the
         * file with a carriage return and reads its answer line by line up to OK or ERROR; prints `#n` before answer n.
         *
         * Lines already waiting are dropped first, and again after a command that got no answer in time: the kernel
         * empties the channel's queue only when its last reader closes it, so while another process keeps it open an
         * unread answer stays and is taken for the next command's, in every later session too.
         */
        private val AT_SCRIPT = """
            exec 3<>/dev/umts_router || exit 4
            drain() { n=0; while [ ${'$'}n -lt 2000 ] && IFS= read -r -t 0.03 line <&3; do n=${'$'}((n+1)); done; }
            drain
            i=0
            while IFS= read -r c; do
              echo "#${'$'}i"; i=${'$'}((i+1))
              printf '%s\r' "${'$'}c" >&3
              ok=0; done=0
              while IFS= read -r -t ${'$'}{2:-3} line <&3; do
                case "${'$'}line" in AT+*) continue;; esac
                echo "${'$'}line"
                case "${'$'}line" in
                  OK*) ok=1; done=1; break;;
                  ERROR*|*"CME ERROR"*) done=1; break;;
                esac
              done
              [ "${'$'}done" = 1 ] || drain
              if [ "${'$'}{3:-0}" = 1 ] && [ "${'$'}ok" = 0 ]; then break; fi
            done < "${'$'}1"
        """.trimIndent() + "\n"

        private const val SCAN_WAIT_S = 240

        /**
         * The networks of an `AT+COPS=?` answer (27.007): `(stat,"long","short","numeric",AcT)` per network and
         * technology. stat 2 is the current one, 3 forbidden; AcT 0/1/3/8 GSM, 2/4/5/6 UMTS, 7/9/10/13 LTE, 11/12 NR.
         */
        fun cops(lines: List<String>): List<com.efira.app.modem.qc.ScannedNetwork> {
            val text = lines.filter { it.startsWith("+COPS:") }.joinToString(",")
            data class Seen(val stat: Int, val long: String, val short: String, val numeric: String, val rat: com.efira.app.modem.Rat?)
            val seen = COPS_ENTRY.findAll(text).map { m ->
                val rat = when (m.groupValues[5].toIntOrNull()) {
                    0, 1, 3, 8 -> com.efira.app.modem.Rat.GSM
                    2, 4, 5, 6 -> com.efira.app.modem.Rat.WCDMA
                    7, 9, 10, 13 -> com.efira.app.modem.Rat.LTE
                    11, 12 -> com.efira.app.modem.Rat.NR
                    else -> null
                }
                Seen(m.groupValues[1].toInt(), m.groupValues[2], m.groupValues[3], m.groupValues[4], rat)
            }.toList()
            return seen.groupBy { it.numeric }.map { (numeric, all) ->
                val name = all.map { it.long }.firstOrNull { it.isNotBlank() && it != numeric } ?: all.map { it.short }.firstOrNull { it.isNotBlank() && it != numeric } ?: numeric
                com.efira.app.modem.qc.ScannedNetwork(
                    mcc = numeric.substring(0, 3).toInt(),
                    mnc = numeric.substring(3).toInt(),
                    mncDigits = numeric.length - 3,
                    name = name,
                    rats = all.mapNotNull { it.rat }.toSet(),
                    serving = all.any { it.stat == 2 },
                    home = false,
                    roaming = false,
                    forbidden = all.any { it.stat == 3 },
                    preferred = false,
                    nameSource = null,
                )
            }.sortedWith(compareBy({ !it.serving }, { it.forbidden }, { it.plmn }))
        }

        private val COPS_ENTRY = Regex("""\((\d),"([^"]*)","([^"]*)","(\d{5,6})",(\d+)\)""")

        private fun readCommand(name: String) = "AT+GOOGGETNV=\"$name\""

        /** The answers in the script's output, by command (null: none came). */
        fun answers(output: String, count: Int): List<Answer?> {
            val out = arrayOfNulls<Answer>(count)
            var index = -1
            var lines = ArrayList<String>()
            fun close() {
                if (index in 0 until count) out[index] = Answer(lines)
            }
            for (raw in output.split('\n')) {
                val line = raw.trim('\r', ' ')
                if (line.isEmpty()) continue
                if (line.startsWith("#") && line.substring(1).toIntOrNull() != null) {
                    close()
                    index = line.substring(1).toInt()
                    lines = ArrayList()
                } else if (index >= 0) {
                    lines += line
                }
            }
            close()
            return out.toList()
        }

        /** A name the AT command can carry (no quotes, no backslash, printable). */
        fun usable(name: String): Boolean =
            name.length in 3..120 && name.none { it == '"' || it == '\\' || it < ' ' || it.code > 0x7E }

        /**
         * NV names in the firmware's strings: the stretch between two source paths with the most name-like strings
         * (the table), plus the UECAPA ones wherever they are.
         */
        fun nameTable(lines: Sequence<String>): List<String> {
            var best: List<String> = emptyList()
            var bestScore = 0
            var run = ArrayList<String>()
            var score = 0
            val apart = HashSet<String>()
            for (line in lines) {
                if (line.startsWith("../")) {
                    if (score > bestScore) {
                        best = run
                        bestScore = score
                    }
                    run = ArrayList()
                    score = 0
                    continue
                }
                run += line
                if (NAME_LIKE.matches(line)) score++
                if (APART.matches(line)) apart += line
            }
            if (bestScore < MIN_TABLE) best = emptyList()
            return (best.asSequence() + apart.asSequence()).filter(::usable).distinct()
                .sortedWith(compareBy<String>({ it.trimStart('!').uppercase() }, { it })).toList()
        }

        /** NV names kept outside the table (the LTE capabilities, some dual-SIM ones); ~95 % of them answer. */
        private val APART = Regex("^(UECAPA|NB_UECAPA|DS)_[A-Z0-9_]+$")

        /** Looks like an NV name: a word, then "_" or "." and more (`UECAPA_…`, `!LTEL1.DRX.…`, `PSS.AIMS.…`). */
        private val NAME_LIKE = Regex("^[!A-Za-z][A-Za-z0-9]*[_.][ -~]*$")
        private const val MIN_TABLE = 2_000

        /** Bump when name discovery changes, so cached lists are read again. */
        private const val NAMES_VERSION = 2

        /** The bytes as the AT command writes them: "32,00". */
        fun hex(bytes: ByteArray): String = bytes.joinToString(",") { "%02X".format(it.toInt() and 0xFF) }

        fun unhex(text: String): ByteArray? {
            if (text.isEmpty()) return ByteArray(0)
            val parts = text.split(',')
            return ByteArray(parts.size) { parts[it].trim().toIntOrNull(16)?.takeIf { v -> v in 0..255 }?.toByte() ?: return null }
        }

        /** A number little-endian over [width] bytes. */
        fun bytesOf(value: Long, width: Int): ByteArray = ByteArray(width) { ((value shr (8 * it)) and 0xFF).toByte() }

        fun numberOf(bytes: ByteArray): Long = bytes.indices.reversed().fold(0L) { acc, i -> (acc shl 8) or (bytes[i].toLong() and 0xFF) }

        private fun safe(text: String) = text.replace(Regex("[^A-Za-z0-9._-]+"), "_")
    }
}
