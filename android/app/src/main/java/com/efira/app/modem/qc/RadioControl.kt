package com.efira.app.modem.qc

import com.efira.app.modem.ModemJournal
import java.io.File

/**
 * Data preferences under Forcing: reads, changes and restores the NV items behind [RadioSettings]. Before an item is
 * first changed, its content (or absence, and whether it was an item file) is saved to [dir]/radio_backup.json, so an
 * undo restores exactly what the modem had, even after the app was closed.
 *
 * Applying: the modem goes to low power, a second later the live switches go over QMI NAS on the SIM's own client,
 * the items are written, EFS is synced and refreshed, and the modem goes online again, with the radio off for about
 * 2 s (traced on an X52). Switches act at once; a setting without one takes effect at the modem's next start
 * ([Applied.needsRestart]). The modem is always put back online, even when a step fails.
 *
 * Where the modem reports a setting's state itself (NR CA, NR UL MIMO: [RadioSetting.told]), on the SIM's client, a
 * switch to the state it already reports is not sent, and undo restores the first reported state. The second SIM's
 * reported states and waiting settings are kept under the key with [SIM2] added. A refused switch is not a failure
 * when the setting has an item: the item is written and applies from the modem's next start (an SM8550 refuses NR UL
 * MIMO on with INVALID_OPERATION). Such a setting is [State.waiting] ([RadioWaiting], radio_waiting.json) until the
 * modem restarts ([restarted]), reports it done, or its items change.
 *
 * Settings the modem keeps itself ([RadioSettings.switches]: EN-DC, Voice over NR…) are read from it and switched
 * over QMI with the radio on, before that window; when one changes the phone's capabilities, the SIM re-registers so
 * the network learns of it.
 */
class RadioControl(private val source: QualcommSource, private val dir: File, private val bootCount: () -> Int = { 0 }) {
    /**
     * The modem's current state: every setting's choice, its modem-kept switches by key (absent if unsupported), and
     * whether a backup exists.
     */
    class State(
        val choices: Map<String, RadioChoice>, val backup: Boolean, val switches: Map<String, Boolean> = emptyMap(), val filter: Filter? = null,
        val category: Category = Category(uplinkCa = true, dl256 = true),
        /** Settings waiting for the modem's next start (it refused their switch), with their value from then. */
        val waiting: Map<String, RadioChoice> = emptyMap(),
        /** Per-band NR MIMO rows held in cap_limit_rf_mimo (empty when absent or in all-band form). */
        val mimoBands: List<NrMimoBand> = emptyList(),
        /** Whether cap_limit_rf_mimo currently holds an all-band UL or DL limit. */
        val mimoAllBandLimited: Boolean = false,
        /** Raw RX0..RX3 mask held in rx_select (null when absent). */
        val rxMask: Int? = null,
        /** Read-only summary of EFS files currently restricting capabilities. */
        val limits: List<ActiveLimit> = emptyList(),
    )

    /**
     * LTE UL CA and DL 256-QAM / 1024-QAM, both set through one LTE UE category ([RadioSettings.lteCategory]). The
     * modem doesn't report them: they are the last values set since boot, else both on (no limit). Kept once for
     * both SIMs: its request, NAS 0x00B0, acts on both on an X52 whichever SIM's client sends it.
     */
    data class Category(val uplinkCa: Boolean, val dl256: Boolean)

    /**
     * The LTE CA combinations filter for the SIM's [network] ("262 01"): whether the modem holds one, and its [text]
     * as typed ([CaFilter]); with none held, the text last set for that network.
     */
    class Filter(val network: String, val on: Boolean, val text: String)

    /**
     * Result of an apply or undo: the error (null if none), whether a change waits for a restart, and a [note] for the
     * log (a switch the modem refused).
     */
    class Applied(val error: String?, val needsRestart: Boolean, val note: String? = null)

    /** Result of the low power window: the error (null if none) and the refused switches with the modem's reply. */
    private class Window(val error: String?, val refused: Map<Sent, String>)

    /** A switch for the low power window, on SIM [slot]'s client. */
    private class Sent(val switch: NasSwitch, val slot: Int)

    /** A live switch to [wanted] for [setting]. */
    private class Live(val setting: RadioSetting, val wanted: RadioChoice, val sent: Sent)

    private val backupFile get() = File(dir, "radio_backup.json")
    private val waitingFile get() = File(dir, "radio_waiting.json")

    @Synchronized
    fun read(slot: Int): State {
        val items = readItems(RadioSettings.all.flatMap { it.files(slot) }.distinct())
        val told = readTold(slot)
        val kept = loadWaiting()
        val left = LinkedHashMap(kept.settings)
        val waiting = LinkedHashMap<String, RadioChoice>()
        val choices = RadioSettings.all.associate { setting ->
            val files = setting.files(slot)
            val held = setting.read(files.associateWith { items[it] })
            val key = slotKey(setting.key, slot)
            // An entry for other items is settled when they are read.
            val entry = kept.settings[key]?.takeIf { it.files == files }
            val waits = setting.waits(entry?.choice, held, told[setting.key])
            if (waits != null) waiting[setting.key] = waits else if (entry != null) left.remove(key)
            setting.key to setting.shown(held, told[setting.key], waits)
        }
        if (left.size != kept.settings.size) saveWaiting(RadioWaiting(kept.boot, left))
        val mimoItem = items[RadioSettings.mimoItemPath(slot)]
        val rxItem = items[RadioSettings.rxSelectPath(slot)]
        val limits = runCatching { readLimits(slot, items) }.getOrDefault(emptyList())
        return State(
            choices, !loadBackup().empty, readSwitches(slot), readFilter(slot), readCategory(), waiting,
            mimoBands = RadioSettings.readMimoTable(mimoItem),
            mimoAllBandLimited = RadioSettings.allBandMimoLimited(mimoItem),
            rxMask = RadioSettings.readRxMask(rxItem),
            limits = limits,
        )
    }

    private fun readLimits(slot: Int, baseItems: Map<String, ByteArray?>): List<ActiveLimit> {
        val allItems = HashMap(baseItems)
        val prunes = LinkedHashMap<String, ByteArray>()
        val suffix = if (slot == 0) "" else RadioLimits.SIM2
        fun matchesSlot(name: String): Boolean =
            if (slot == 0) !name.endsWith(RadioLimits.SIM2) else name.endsWith(RadioLimits.SIM2)
        val efsEntries = runCatching { source.efsList(RadioLimits.LTE_RRC.trimEnd('/')) }.getOrDefault(emptyList())
        val capEntries = runCatching { source.efsList(RadioLimits.LTE_CAP.trimEnd('/')) }.getOrDefault(emptyList())
        val nrEntries = runCatching { source.efsList(RadioLimits.NR_RRC.trimEnd('/')) }.getOrDefault(emptyList())
        val rrcEntries = runCatching { source.efsList(RadioLimits.LTE_RRC_DIR.trimEnd('/')) }.getOrDefault(emptyList())

        fun readIfListed(dir: String, entries: List<EfsEntry>, name: String) {
            if (entries.any { !it.directory && it.name == name }) {
                val path = dir + name
                if (path !in allItems) source.efsRead(path, 4096)?.let { allItems[path] = it }
            }
        }
        readIfListed(RadioLimits.LTE_RRC, efsEntries, "disable_4l_per_band$suffix")
        readIfListed(RadioLimits.LTE_RRC_DIR, rrcEntries, "disable_4l_per_band$suffix")
        readIfListed(RadioLimits.LTE_RRC, efsEntries, "max_cc_supported$suffix")
        readIfListed(RadioLimits.LTE_CAP, capEntries, "max_cc_supported$suffix")
        if (allItems[RadioLimits.LTE_RRC + "lte_feature_disable$suffix"] == null) {
            readIfListed(RadioLimits.LTE_CAP, capEntries, "lte_feature_disable$suffix")
        }
        readIfListed(RadioLimits.NR_RRC, nrEntries, "cap_limit_bw$suffix")
        readIfListed(RadioLimits.NR_RRC, nrEntries, "cap_per_plmn_limit_bw$suffix")
        val pruneDirs = listOf(
            RadioLimits.LTE_RRC to efsEntries,
            RadioLimits.LTE_CAP to capEntries,
            RadioLimits.NR_RRC to nrEntries,
        )
        for ((dir, entries) in pruneDirs) {
            for (entry in entries) {
                val isPrune = entry.name.startsWith("cap_prune") || entry.name.startsWith("prune_ca_combos")
                if (!entry.directory && isPrune && matchesSlot(entry.name)) {
                    val path = dir + entry.name
                    source.efsRead(path, 4096)?.let { prunes[path] = it }
                }
            }
        }
        return RadioLimits.summarize(slot, allItems, prunes)
    }

    /** The app restarted the modem: whatever waited for that is done, or won't happen. */
    @Synchronized
    fun restarted() {
        waitingFile.delete()
    }

    private fun loadWaiting(): RadioWaiting = RadioWaiting.fromJson(runCatching { waitingFile.readText() }.getOrNull(), bootCount())

    private fun saveWaiting(waiting: RadioWaiting) {
        if (waiting.settings.isEmpty()) {
            waitingFile.delete()
            return
        }
        runCatching {
            dir.mkdirs()
            val part = File(dir, waitingFile.name + ".part")
            part.writeText(waiting.toJson())
            if (!part.renameTo(waitingFile)) part.delete()
        }
    }

    private val categoryFile get() = File(dir, "lte_category.json")

    /** Values set since the phone last booted; a reboot restores the modem's own as far as is known. */
    private fun readCategory(): Category {
        val kept = runCatching { org.json.JSONObject(categoryFile.readText()) }.getOrNull()?.takeIf { it.optInt("boot", -1) == bootCount() }
        return Category(kept?.optBoolean("uplinkCa", true) ?: true, kept?.optBoolean("dl256", true) ?: true)
    }

    /** Sets the LTE category for these two in the low power window (radio off about 2 s), on SIM [slot]'s client. */
    @Synchronized
    fun category(slot: Int, category: Category): Applied {
        val window = applyWindow(listOf(Sent(RadioSettings.lteCategory(category.uplinkCa, category.dl256), slot)), emptyMap())
        (window.error ?: window.refused.values.firstOrNull())?.let { return Applied(it, false) }
        runCatching {
            dir.mkdirs()
            categoryFile.writeText(org.json.JSONObject().put("boot", bootCount()).put("uplinkCa", category.uplinkCa).put("dl256", category.dl256).toString())
        }
        return Applied(null, false)
    }

    private val filterFile get() = File(dir, "ca_filter.json")

    /** Filters set here, by network, as typed; [readFilter] returns them while the modem holds none. */
    private fun typedFilters(): org.json.JSONObject = runCatching { org.json.JSONObject(filterFile.readText()) }.getOrNull() ?: org.json.JSONObject()

    private fun readFilter(slot: Int): Filter? {
        val (network, held) = runCatching { source.caFilterRead(slot) }.getOrNull() ?: return null
        return Filter(network, held.isNotEmpty(), if (held.isNotEmpty()) CaFilter.toText(held) else typedFilters().optString(network))
    }

    /**
     * Sets the LTE CA combinations filter for the SIM's network ([text] as typed), or removes it. The modem stores and
     * reports it at once but rebuilds its list only after the low power window, which is opened for it; the SIMs then
     * re-register and the network asks for the list again. A detach and attach without the window wasn't enough on a
     * SM8550: it kept reporting every combination until the modem restarted. Without [window] it waits
     * for the window another setting opens right after.
     */
    @Synchronized
    fun filter(slot: Int, on: Boolean, text: String, window: Boolean = true): Applied {
        val modem = if (on) CaFilter.toModem(text)?.takeIf { it.isNotEmpty() } ?: return Applied("the filter is not written as combinations (7c4c 3c4 1a4; …)", false) else ""
        val network = source.caFilterRead(slot)?.first ?: return Applied("no serving network", false)
        source.caFilterWrite(slot, modem)?.let { return Applied(it, false) }
        runCatching {
            dir.mkdirs()
            filterFile.writeText(typedFilters().put(network, text.trim()).toString())
        }
        return Applied(if (window) applyWindow(emptyList(), emptyMap()).error else null, false)
    }

    /**
     * Setting states the modem reports itself for the SIM, by key, asked on that SIM's client like the switches. A
     * modem without the request, or an older helper, reports none.
     */
    private fun readTold(slot: Int): Map<String, RadioChoice> {
        val settings = RadioSettings.all.mapNotNull { setting -> setting.told?.let { setting.key to it } }
        val answers = runCatching { source.nasGet(slot, settings.map { (_, told) -> told.get }) }.getOrDefault(emptyMap())
        return settings.mapNotNull { (key, told) -> answers[told.get]?.let(told.read)?.let { key to it } }.toMap()
    }

    /** Modem-kept switches as reported; a failed read leaves them out instead of failing the whole state. */
    private fun readSwitches(slot: Int): Map<String, Boolean> {
        val answers = runCatching { source.nasGet(slot, RadioSettings.switches.map { it.get }.distinct()) }.getOrDefault(emptyMap())
        answers[RadioSettings.DSDA_TOLD]?.let { told ->
            ModemJournal.add("NAS 0x%04X (DSDA): %s".format(RadioSettings.DSDA_TOLD, told.entries.joinToString(" ") { (type, value) -> "%02X=".format(type) + value.joinToString("") { "%02X".format(it) } }), slot)
        }
        return RadioSettings.switches.mapNotNull { switch -> answers[switch.get]?.let(switch.read)?.let { switch.key to it } }.toMap()
    }

    /**
     * Sets the modem-kept switches (by key) with the radio on. The first refusal stops it; the SIM re-registers when a
     * switch the network must learn of went through.
     */
    @Synchronized
    fun switch(slot: Int, changes: Map<String, Boolean>): Applied {
        var reattach = false
        // A request carrying other switches' values (the DSDA pair) sends them as reported, with the changes applied.
        val told = if (RadioSettings.switches.any { it.key in changes && it.setWith != null }) readSwitches(slot) + changes else changes
        for (switch in RadioSettings.switches) {
            val on = changes[switch.key] ?: continue
            val request = switch.setWith?.invoke(on, told) ?: switch.set(on)
            source.nasSwitch(request, slot)?.let { return Applied("${switch.title}: ${it.message}", false).also { if (reattach) source.reattach(slot) } }
            reattach = reattach || switch.reattach
        }
        return Applied(if (reattach) source.reattach(slot) else null, false)
    }

    /** Sets the given settings (by key) and optional per-band NR MIMO table / LTE RX mask; the others stay as they are. */
    @Synchronized
    fun apply(
        slot: Int,
        changes: Map<String, RadioChoice>,
        mimoBands: List<NrMimoBand>? = null,
        rxMask: Pair<Boolean, Int?>? = null,
    ): Applied {
        val hasRxChange = rxMask?.first == true
        val settings = RadioSettings.all.filter { it.key in changes }
        if (settings.isEmpty() && mimoBands == null && !hasRxChange) return Applied(null, false)
        val mimoPath = RadioSettings.mimoItemPath(slot)
        val rxPath = RadioSettings.rxSelectPath(slot)
        val extraPaths = listOfNotNull(mimoPath.takeIf { mimoBands != null }, rxPath.takeIf { hasRxChange })
        val paths = (settings.flatMap { it.files(slot) } + extraPaths).distinct()
        val now = readItems(paths)
        // New content per setting; two settings sharing an item (NR UL / DL MIMO) see each other's change.
        // Restoring the modem's own value uses what the phone held before the app first changed the item.
        val before = loadBackup().items
        val next = HashMap(now)
        for (setting in settings) {
            val mine = setting.files(slot).associateWith { next[it] }
            next.putAll(setting.contentFor(changes.getValue(setting.key), mine, mine.keys.filter(before::containsKey).associateWith { before.getValue(it).content }))
        }
        if (mimoBands != null) next[mimoPath] = RadioSettings.writeMimoTable(mimoBands)
        if (hasRxChange) {
            val wanted = rxMask.second
            next[rxPath] = if (wanted == null && rxPath in before) before.getValue(rxPath).content else RadioSettings.writeRxMask(wanted)
        }
        val writes = paths.filter { !(next[it] contentEquals now[it]) }.associateWith { next[it] }
        val told = readTold(slot)
        val switches = settings.mapNotNull { setting -> changes.getValue(setting.key).let { wanted -> switchOf(setting, wanted, told)?.let { Live(setting, wanted, Sent(it, slot)) } } }
        if (switches.isEmpty() && writes.isEmpty()) return Applied(null, false)
        // A setting sharing a written item (NR UL MIMO when DL or table changes) is restored with it; keep its reported state.
        val affected = RadioSettings.all.filter { it.key in changes || it.files(slot).any(writes::containsKey) }
        val touched = affected.map { it.key }
        keepOriginals(slot, writes.keys, now, told.filterKeys { it in touched })
        // Restored content is written as it was saved: as an item or a regular file.
        val window = applyWindow(switches.map { it.sent }, writes.mapValues { (path, content) -> content to (before[path]?.takeIf { it.content contentEquals content }?.item ?: true) })
        return applied(listOf(slot), window, switches, affected, writes.keys, settings.filter { told[it.key] == changes[it.key] }.map { it.key }.toSet())
    }

    /** The live switch to [wanted]; none for a setting without one, or when the modem reports it already set. */
    private fun switchOf(setting: RadioSetting, wanted: RadioChoice, told: Map<String, RadioChoice>): NasSwitch? =
        if (told[setting.key] == wanted) null else setting.live?.invoke(wanted)

    /**
     * Result of a window for the SIMs in [slots] (the first is the page's): a setting whose item was [written] applies
     * at once if its switch went through or the modem reported it [already] set (keys, on the first SIM), else from
     * the modem's next start; one whose switch was refused waits for that start. On the other SIM only the setting's
     * own copies count: an item both SIMs share is settled with the first.
     */
    private fun applied(slots: List<Int>, window: Window, switches: List<Live>, settings: List<RadioSetting>, written: Set<String>, already: Set<String>): Applied {
        val refused = switches.filter { it.sent in window.refused }
        val taken = (switches - refused.toSet()).map { slotKey(it.setting.key, it.sent.slot) }.toSet() + already.map { slotKey(it, slots.first()) }
        val restart = refused.isNotEmpty() || slots.any { slot ->
            settings.any { setting ->
                slotKey(setting.key, slot) !in taken && setting.files(slot).any(written::contains) && (slot == slots.first() || ownCopies(setting, slot))
            }
        }
        // These settings' waiting entries are replaced; a refusal waits only if the window went through.
        val waiting = loadWaiting()
        val replaced = slots.flatMap { slot -> settings.map { slotKey(it.key, slot) } }.toSet()
        val left = waiting.settings.filterKeys { it !in replaced }
        val added = if (window.error == null) refused.associate { slotKey(it.setting.key, it.sent.slot) to RadioWaiting.Entry(it.wanted, it.setting.files(it.sent.slot)) } else emptyMap()
        if (left.size != waiting.settings.size || added.isNotEmpty()) saveWaiting(RadioWaiting(waiting.boot, left + added))
        val note = refused.joinToString("; ") { "${slotKey(it.setting.key, it.sent.slot)}: ${window.refused[it.sent]} After a restart" }.ifEmpty { null }
        return Applied(window.error, restart, note)
    }

    /**
     * Restores every item the app changed (both SIMs') and the live settings with them, then drops the backup. Live
     * settings are put back on this SIM, and on the other one where its own copies or its reported state were saved.
     */
    @Synchronized
    fun undo(slot: Int): Applied {
        val backup = loadBackup()
        if (backup.empty) return Applied(null, false)
        val restored = backup.items.mapValues { (_, saved) -> saved.content }
        val other = SLOTS.filter { it != slot }
        // Live settings return to what the modem reported before the first change, else to what restored items say.
        val switches = (listOf(slot) + other).flatMap { sim ->
            val settings = RadioSettings.all.filter { setting ->
                setting.live != null && (sim == slot || slotKey(setting.key, sim) in backup.told || ownCopies(setting, sim) && setting.files(sim).any(restored::containsKey))
            }
            if (settings.isEmpty()) return@flatMap emptyList()
            val told = readTold(sim)
            settings.mapNotNull { setting ->
                val files = setting.files(sim)
                val wanted = backup.told[slotKey(setting.key, sim)] ?: run {
                    if (files.none(restored::containsKey)) return@mapNotNull null
                    setting.read(files.associateWith { if (it in restored) restored[it] else readItems(listOf(it))[it] })
                }
                switchOf(setting, wanted, told)?.let { Live(setting, wanted, Sent(it, sim)) }
            }
        }
        val window = applyWindow(switches.map { it.sent }, backup.items.mapValues { (_, saved) -> saved.content to saved.item })
        if (window.error == null) backupFile.delete()
        return applied(listOf(slot) + other, window, switches, RadioSettings.all, restored.keys, emptySet())
    }

    /** Whether the setting's items for SIM [slot] are that SIM's own copies, not shared with the other SIM. */
    private fun ownCopies(setting: RadioSetting, slot: Int): Boolean = SLOTS.any { it != slot && setting.files(it) != setting.files(slot) }

    /**
     * The apply sequence: low power, switches, items, commit, online. Online is always requested at the end; commit
     * only when an item was written.
     */
    private fun applyWindow(switches: List<Sent>, writes: Map<String, Pair<ByteArray?, Boolean>>): Window {
        var error: String? = null
        val refused = LinkedHashMap<Sent, String>()
        try {
            source.modemMode(lowPower = true)
            // Sent immediately, the switches are refused (INTERNAL): wait a second first.
            Thread.sleep(SETTLE_MS)
            for (sent in switches) {
                val failure = source.lowPowerSwitch(sent.switch, sent.slot) ?: continue
                if (failure.refused) refused[sent] = failure.message else error = error ?: failure.message
            }
            for ((path, value) in writes) {
                val (content, item) = value
                if (content == null) source.efsDelete(path) else source.efsWrite(path, content, item)
            }
            if (writes.isNotEmpty()) source.efsCommit()
        } catch (failure: Exception) {
            error = failure.message ?: failure.javaClass.simpleName
        } finally {
            runCatching { source.modemMode(lowPower = false) }.onFailure { error = error ?: (it.message ?: "online failed") }
        }
        return Window(error, refused)
    }

    private fun readItems(paths: List<String>): Map<String, ByteArray?> = paths.associateWith { source.efsRead(it, 4096) }

    /**
     * Saves the content of [paths] before their first change, and the modem's reported state of the touched settings
     * on SIM [slot] ([told]); what is already saved stays. A setting whose item the app changed before the modem was
     * asked has no such first state: what it reports now is the app's doing, so it isn't saved.
     */
    private fun keepOriginals(slot: Int, paths: Collection<String>, now: Map<String, ByteArray?>, told: Map<String, RadioChoice>) {
        val backup = loadBackup()
        val fresh = paths.filter { it !in backup.items }
        val freshTold = told.filter { (key, _) -> slotKey(key, slot) !in backup.told && RadioSettings.all.first { it.key == key }.files(slot).none(backup.items::containsKey) }
            .mapKeys { slotKey(it.key, slot) }
        if (fresh.isEmpty() && freshTold.isEmpty()) return
        val items = LinkedHashMap(backup.items)
        for (path in fresh) items[path] = RadioBackup.Saved(now[path], now[path] == null || source.efsIsItem(path))
        dir.mkdirs()
        val part = File(dir, backupFile.name + ".part")
        part.writeText(RadioBackup(items, backup.told + freshTold).toJson())
        if (!part.renameTo(backupFile)) part.delete()
    }

    private fun loadBackup(): RadioBackup = runCatching { RadioBackup.fromJson(backupFile.readText()) }.getOrNull() ?: RadioBackup(emptyMap())

    companion object {
        private const val SETTLE_MS = 1_200L

        /** The SIM slots of a dual SIM modem. */
        private val SLOTS = listOf(0, 1)

        /** Added to a setting's key for the second SIM's reported state and waiting entry. */
        const val SIM2 = "@sim2"

        /** A setting's key for SIM [slot] in the backup and the waiting list; the first SIM's is the key itself. */
        fun slotKey(key: String, slot: Int): String = if (slot == 0) key else key + SIM2
    }
}
