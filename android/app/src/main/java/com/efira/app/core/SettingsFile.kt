package com.efira.app.core

import android.content.Context
import android.content.Intent
import android.os.Build
import com.efira.app.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

/**
 * Settings backup. Writes the chosen settings to one file to keep or move to another phone, and restores such a
 * file. Five parts, each optional: modem page customisation, other settings (including TDD frames), forcing templates,
 * speed test servers and options, and scripts.
 *
 * A part is a set of preference keys, each written with its type ([write]), so the file carries whatever later versions
 * add. Never included: state the app learns or keeps itself (gNB lengths, bands seen, GNSS gain, map position,
 * one-time prompts), what forcing saves to restore the modem (NR mode, usage, PLMN, masks: wrong on another phone),
 * histories, logs and imported cell files.
 *
 * Restoring ([parse], [apply]) replaces the chosen parts and restarts the app, since each screen reads its settings at
 * start. [reset] returns chosen parts to defaults. Both first save everything currently set ([before]), so an unwanted
 * file or link can be undone.
 */
object SettingsFile {
    enum class Part(val id: String) {
        CUSTOMIZATION("customization"),
        SETTINGS("settings"),
        FORCING("forcing"),
        SPEEDTEST("speedtest"),
        SCRIPTS("scripts"),
    }

    /** Why a [before] copy was saved: an import, a reset, or restoring such a copy. */
    enum class Before(val id: String) { IMPORT("import"), RESET("reset"), RESTORE("restore") }

    /**
     * A parsed file: its parts (preferences file → key → value) and where it was made. [before] is set for the copy
     * saved before the last change ([SettingsFile.before]); its empty parts are kept, so restoring them clears them.
     */
    class Parsed(
        val parts: Map<Part, Map<String, Map<String, Any>>>,
        val made: Long?,
        val device: String?,
        val app: String?,
        val before: Before? = null,
    ) {
        /** Size of a part: settings changed, templates, servers added, or scripts. */
        fun count(part: Part): Int {
            val files = parts[part] ?: return 0
            fun array(file: String, key: String): Int =
                (files[file]?.get(key) as? String)?.let { runCatching { Json.parseToJsonElement(it).jsonArray.size }.getOrNull() } ?: 0
            return when (part) {
                Part.FORCING -> array(PRESETS, "presets")
                Part.SPEEDTEST -> array(SPEEDTEST, "servers")
                Part.SCRIPTS -> array(SCRIPTS, "scripts")
                else -> files.values.sumOf { it.size }
            }
        }

        /** Names of the part's items that have one: scripts, forcing templates. */
        fun names(part: Part): List<String> {
            val files = parts[part] ?: return emptyList()
            fun names(file: String, key: String): List<String> = (files[file]?.get(key) as? String)?.let { text ->
                runCatching {
                    Json.parseToJsonElement(text).jsonArray.mapNotNull { each ->
                        (each as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
                    }
                }.getOrNull()
            }.orEmpty()
            return when (part) {
                Part.FORCING -> names(PRESETS, "presets")
                Part.SCRIPTS -> names(SCRIPTS, "scripts")
                else -> emptyList()
            }
        }
    }

    /** A settings file opened from another app, waiting to be imported. */
    val incoming = MutableStateFlow<Parsed?>(null)

    /** File name with today's date. */
    fun fileName(): String = "efira-settings-" + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()) + ".json"

    /** The [picked] parts of the current settings, as file text. */
    fun write(context: Context, settings: Settings, picked: Set<Part>, before: Before? = null): String {
        val root = buildJsonObject {
            put("efira", KIND)
            put("version", VERSION)
            if (before != null) put("before", before.id)
            put("made", System.currentTimeMillis())
            put("device", device())
            put("app", "$APP_NAME ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            put(
                "parts",
                buildJsonObject {
                    for (part in Part.entries) {
                        if (part !in picked) continue
                        put(
                            part.id,
                            buildJsonObject {
                                for ((file, wanted) in sources(settings, part)) {
                                    val values = context.getSharedPreferences(file, Context.MODE_PRIVATE).all.filterKeys(wanted)
                                    if (values.isEmpty()) continue
                                    put(file, buildJsonObject { values.toSortedMap().forEach { (key, value) -> typed(value)?.let { put(key, it) } } })
                                }
                            },
                        )
                    }
                },
            )
        }
        return pretty.encodeToString(JsonObject.serializer(), root)
    }

    /** Parses [text] as a settings file; null if it is not one or has a newer version than this app version reads. */
    fun parse(text: String): Parsed? = read(text, kept = false)

    /** The settings saved before the last import or reset; null before the first. */
    fun before(context: Context): Parsed? = runCatching { keptFile(context).readText() }.getOrNull()?.let { read(it, kept = true) }

    /** Every part with nothing set; [changes] against it gives what is set now, per part. */
    val defaults: Parsed get() = Parsed(Part.entries.associateWith { emptyMap() }, null, null, null)

    /** Resets the [picked] parts to defaults, saving the current settings first ([before]), then restarts the app. */
    fun reset(context: Context, settings: Settings, picked: Set<Part>) = apply(context, settings, defaults, picked, Before.RESET)

    /** [kept]: reading the saved [before] copy, with its own marker and its empty parts. */
    private fun read(text: String, kept: Boolean): Parsed? {
        val root = runCatching { Json.parseToJsonElement(text.trim()).jsonObject }.getOrNull() ?: return null
        if (root["efira"]?.jsonPrimitive?.contentOrNull != KIND) return null
        if ((root["version"]?.jsonPrimitive?.intOrNull ?: 0) > VERSION) return null
        val parts = root["parts"] as? JsonObject ?: return null
        val read = Part.entries.mapNotNull { part ->
            val files = parts[part.id] as? JsonObject ?: return@mapNotNull null
            val values = files.mapNotNull { (file, keys) ->
                val map = (keys as? JsonObject)?.mapNotNull { (key, value) -> untyped(value)?.let { key to it } }?.toMap()
                map?.takeIf { it.isNotEmpty() }?.let { file to it }
            }.toMap()
            part.takeIf { kept || values.isNotEmpty() }?.let { it to values }
        }.toMap()
        if (read.isEmpty()) return null
        return Parsed(
            read,
            root["made"]?.jsonPrimitive?.longOrNull,
            root["device"]?.jsonPrimitive?.contentOrNull?.take(80),
            root["app"]?.jsonPrimitive?.contentOrNull?.take(60),
            if (kept) root["before"]?.jsonPrimitive?.contentOrNull.let { id -> Before.entries.firstOrNull { it.id == id } ?: Before.IMPORT } else null,
        )
    }

    /**
     * Replaces the [picked] parts with those of [file]: removes each part's keys, then writes the file's (only keys the
     * part owns, so a file cannot reach the app's internal state). Commits at once, then restarts the app. Everything
     * set before is saved first ([before]), marked [why].
     */
    fun apply(context: Context, settings: Settings, file: Parsed, picked: Set<Part>, why: Before = if (file.before != null) Before.RESTORE else Before.IMPORT) {
        keep(context, write(context, settings, Part.entries.toSet(), why))
        for (part in picked) {
            val given = file.parts[part] ?: continue
            for ((name, wanted) in sources(settings, part)) {
                val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
                val editor = prefs.edit()
                prefs.all.keys.filter(wanted).forEach(editor::remove)
                given[name]?.forEach { (key, value) ->
                    if (!wanted(key)) return@forEach
                    @Suppress("UNCHECKED_CAST")
                    when (value) {
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Float -> editor.putFloat(key, value)
                        is String -> editor.putString(key, value)
                        is Set<*> -> editor.putStringSet(key, value as Set<String>)
                    }
                }
                editor.commit()
            }
        }
        restart(context)
    }

    /**
     * What [file] would change, per part: keys (`<preferences file>/<key>`) whose value differs from now, plus keys set
     * now that the file lacks (they revert to defaults). An empty set means no change.
     */
    fun changes(context: Context, settings: Settings, file: Parsed): Map<Part, Set<String>> = file.parts.keys.associateWith { part ->
        val given = file.parts.getValue(part)
        sources(settings, part).flatMap { (name, wanted) ->
            val now = context.getSharedPreferences(name, Context.MODE_PRIVATE).all.filterKeys(wanted)
            val next = given[name].orEmpty().filterKeys(wanted)
            (now.keys + next.keys).filterNot { same(now[it], next[it]) }.map { "$name/$it" }
        }.toSet()
    }

    /** Saves the [before] copy atomically, replacing the previous one. */
    private fun keep(context: Context, text: String) {
        val file = keptFile(context)
        val next = File(file.path + ".new")
        runCatching {
            next.writeText(text)
            if (!next.renameTo(file)) error("not kept")
        }.onFailure { next.delete() }
    }

    private fun keptFile(context: Context) = File(context.filesDir, "settings-before.json")

    /** Compares stored values; numbers by value, since a number from the file may have another type than stored. */
    private fun same(a: Any?, b: Any?): Boolean =
        if (a is Number && b is Number) a.toDouble() == b.toDouble() else a == b

    /** Restarts the app in a new process on its first page, as an update does. */
    private fun restart(context: Context) {
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.component?.let { launch ->
            runCatching { context.startActivity(Intent.makeRestartActivityTask(launch)) }
        }
        Runtime.getRuntime().exit(0)
    }

    /** The preferences files of a part, each with a filter for its keys. */
    private fun sources(settings: Settings, part: Part): List<Pair<String, (String) -> Boolean>> {
        val custom = settings.simScoped.map { it.key }.toSet() + CUSTOMIZATION_KEYS
        fun customization(key: String) = key.substringBefore('@') in custom
        return when (part) {
            Part.CUSTOMIZATION -> listOf("settings" to ::customization)
            Part.SETTINGS -> listOf(
                "settings" to { key: String -> !customization(key) && key !in APP_STATE }, "tdd_frames" to { _: String -> true },
                "cell_files" to { key: String -> key == CellFiles.LOOKS },
            )
            Part.FORCING -> listOf("modem_forcing_presets" to { key: String -> key == "presets" })
            Part.SPEEDTEST -> listOf(SPEEDTEST to { key: String -> key != "history" })
            Part.SCRIPTS -> listOf(SCRIPTS to { key: String -> key != "runs" })
        }
    }

    /** A preference value with its type, as stored in the file. */
    private fun typed(value: Any?): JsonObject? = when (value) {
        is Boolean -> buildJsonObject { put("bool", value) }
        is Int -> buildJsonObject { put("int", value) }
        is Long -> buildJsonObject { put("long", value) }
        is Float -> buildJsonObject { put("float", value) }
        is String -> buildJsonObject { put("string", value) }
        is Set<*> -> buildJsonObject { put("strings", buildJsonArray { value.filterIsInstance<String>().sorted().forEach { add(JsonPrimitive(it)) } }) }
        else -> null
    }

    private fun untyped(element: kotlinx.serialization.json.JsonElement): Any? {
        val entry = (element as? JsonObject)?.entries?.singleOrNull() ?: return null
        val value = entry.value
        return when (entry.key) {
            "bool" -> (value as? JsonPrimitive)?.booleanOrNull
            "int" -> (value as? JsonPrimitive)?.intOrNull
            "long" -> (value as? JsonPrimitive)?.longOrNull
            "float" -> (value as? JsonPrimitive)?.doubleOrNull?.toFloat()
            "string" -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            "strings" -> (value as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
            else -> null
        }
    }

    private fun device(): String = listOf(Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, Build.MODEL).filter { it.isNotBlank() }.joinToString(" ")

    /** Creator name written into the file. */
    private const val APP_NAME = "Efira"
    private const val KIND = "settings"
    private const val VERSION = 1
    private const val PRESETS = "modem_forcing_presets"
    private const val SPEEDTEST = "speedtest"
    private const val SCRIPTS = "scripts"

    /** Customisation keys besides the per-SIM ones ([Settings.simScoped]). */
    private val CUSTOMIZATION_KEYS = setOf("modemPageOrder", "modemSignallingHidden", "modemSignallingTemplates", "modemChartSpan", "modemScale", "modemMessageZoom", "modemMessageBytes")

    /** App state stored among the settings: never exported or imported. */
    private val APP_STATE = setOf("modemBatteryAsked", "modemAccessShown", "modemBarHidden", "modemBarHintShown", "cameraLat", "cameraLon", "cameraZoom")

    private val pretty = Json { prettyPrint = true }
}
