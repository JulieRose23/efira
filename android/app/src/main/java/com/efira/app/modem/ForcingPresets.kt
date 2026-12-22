package com.efira.app.modem

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A forcing template: the technologies, NR mode and bands a SIM is held to, plus optional locks. The first three are
 * complete: [technologies] null means all the modem has, [nrMode] null the modem's own mode, a family absent from
 * [bands] all its bands. [usage] is the usage setting; [cells] (LTE cells of one channel, PCI −1 = the whole channel),
 * [nrCells] and [plmn] (manual selection) are applied after the rest, in that order (a cell lock to release goes
 * first). Null leaves any of these four as it is, except a held cell lock the template rules out ([strayLock]) and
 * what the template it replaces had set ([after]). An empty [name] means the [summary] names it.
 *
 * Bands are stored by the list layout of the phone the template was made on (one NR list, or NR SA and NSA apart) and
 * mapped across on other modems ([bandsFor]).
 */
data class ForcingPreset(
    val id: String,
    val name: String,
    val technologies: Set<Rat>?,
    val nrMode: NrMode?,
    val bands: Map<BandFamily, Set<Int>>,
    /** Not [PlmnLock.manual]: back to automatic selection ([after]). */
    val plmn: PlmnLock? = null,
    /** Empty releases any cell lock: a failed template's rollback ([of] with exact) and [after]. */
    val cells: List<CellLock>? = null,
    val usage: UsageSetting? = null,
    /** NR cell lock, one cell or a whole channel (PCI −1); empty releases it, as with [cells]. */
    val nrCells: List<CellLock>? = null,
) {
    /** One-line summary ("NR SA only · n78", "LTE + NR NSA", "LTE only · B3, B20"); empty when it holds nothing. */
    fun summary(): String = buildList {
        val mode = nrMode?.takeIf { technologies == null || Rat.NR in technologies }
        fun rat(rat: Rat) = if (rat == Rat.NR && mode != null) "NR ${mode.label}" else rat.label
        when {
            technologies == null -> mode?.let { add("NR ${it.label}") }
            technologies.size == 1 -> add(rat(technologies.single()) + " only")
            else -> add(technologies.sortedBy { it.ordinal }.joinToString(" + ", transform = ::rat))
        }
        val split = BandFamily.NR_SA in bands && BandFamily.NR_NSA in bands
        for (family in SUMMARY_ORDER) {
            val list = bands[family]?.takeIf { it.isNotEmpty() } ?: continue
            val names = list.sorted().joinToString(", ") { family.prefix + it }
            add(if (split && family == BandFamily.NR_SA) "SA $names" else if (split && family == BandFamily.NR_NSA) "NSA $names" else names)
        }
        cells?.takeIf { it.isNotEmpty() }?.let { add("cell " + it.joinToString(", ") { cell -> if (cell.pci < 0) "${cell.earfcn}" else "${cell.earfcn}/${cell.pci}" }) }
        nrCells?.firstOrNull()?.let { add("NR cell " + if (it.pci < 0) "${it.earfcn}" else "${it.earfcn}/${it.pci}") }
        plmn?.takeIf { it.manual }?.let { add("PLMN $it") }
        usage?.let { add(it.label) }
    }.joinToString(" · ")

    val title: String get() = name.trim().ifEmpty { summary() }

    /** Technologies to hold, limited to what [state]'s modem has; if none are named, those Android leaves enabled. */
    fun technologiesFor(state: Forcing): Set<Rat> = technologies?.intersect(state.available) ?: state.openTechnologies

    /**
     * Bands of [family] to hold; null means all. A single NR list applies to both lists of a modem that keeps two; two
     * lists map to the one for the template's mode (their union for SA+NSA).
     */
    fun bandsFor(family: BandFamily): Set<Int>? = bands[family] ?: when (family) {
        BandFamily.NR -> when (nrMode) {
            NrMode.SA -> bands[BandFamily.NR_SA] ?: bands[BandFamily.NR_NSA]
            NrMode.NSA -> bands[BandFamily.NR_NSA] ?: bands[BandFamily.NR_SA]
            else -> listOfNotNull(bands[BandFamily.NR_SA], bands[BandFamily.NR_NSA]).reduceOrNull { a, b -> a union b }
        }
        BandFamily.NR_SA, BandFamily.NR_NSA -> bands[BandFamily.NR]
        else -> null
    }

    /**
     * What this modem lacks for the template (a technology, or all bands of a list: "n78"), as a line; null when it can
     * be applied. A list the modem has only some bands of is reduced to those.
     */
    fun missing(state: Forcing): String? {
        // A network lock where this access path cannot set one (MediaTek).
        if (plmn?.manual == true && state.plmn == null) return "PLMN $plmn"
        // A usage setting where the path cannot set it (MediaTek; Android without the setting).
        if (usage != null && state.usage == null) return usage.label
        // A cell lock where the modem takes none, or a whole channel where it locks only cells.
        cells?.takeIf { it.isNotEmpty() }?.let { wanted ->
            if (state.lteCells == null || wanted.any { it.pci < 0 } && !state.pciOptional) return "cell " + wanted.first().earfcn
        }
        // An NR cell lock where the path cannot set one.
        nrCells?.firstOrNull()?.let { if (state.nrCells == null) return "NR cell " + it.earfcn }
        technologies?.minus(state.available)?.takeIf { it.isNotEmpty() }?.let { lacking ->
            return lacking.sortedBy { it.ordinal }.joinToString(", ") { it.label }
        }
        val technologies = technologiesFor(state)
        if (technologies.isEmpty()) return ""
        for (family in state.families) {
            if (!relevant(family, technologies)) continue
            val wanted = bandsFor(family) ?: continue
            if (wanted.isNotEmpty() && (wanted intersect state.hardware[family].orEmpty()).isEmpty()) {
                return wanted.sorted().joinToString(", ") { family.prefix + it }
            }
        }
        return null
    }

    fun heldBy(state: Forcing): Boolean = missing(state) == null && next(state) == null

    /**
     * The next single change [state] needs to match the template, or null when done. Order: release of a cell lock the
     * template rules out, bands of each technology in use (NR first), NR mode, usage setting, technologies, then cells
     * and network. Changes that can take the phone off the air come after the ones the radio may refuse (without root,
     * a Qualcomm radio locks NR bands only while it sees a cell on them), so a refusal leaves the SIM where it was. One
     * change at a time, since each can change what the modem reports about the others (Qualcomm reveals separate NR
     * lists only after the first change; Shannon enables a technology through its band list).
     */
    fun next(state: Forcing): ForcingCommand? = next(state, every = false)

    /**
     * [every]: also restore band lists of disabled technologies (rollback), except lists the template holds empty:
     * Shannon disables a technology by emptying its list, and setting the network type empties it again.
     */
    private fun next(state: Forcing, every: Boolean): ForcingCommand? {
        val technologies = technologiesFor(state)
        if (technologies.isEmpty()) return null
        // Cell locks to release go first: a Shannon release puts back the band choice from before the lock.
        if (cells?.isEmpty() == true) cellsCommand(state)?.let { return it }
        if (nrCells?.isEmpty() == true) nrCellsCommand(state)?.let { return it }
        if (!every) strayLock(state, technologies)?.let { return it }
        if (state.lockOnRestart) {
            val lteLock = cellsCommand(state).takeIf { it is ForcingCommand.LockCells && Rat.LTE in technologies }
            // The modem takes no network while a cell lock waits for its restart: the network first.
            if (lteLock != null || nrCellsCommand(state) is ForcingCommand.LockNrCell) plmnCommand(state)?.let { return it }
            // A Shannon LTE lock rewrites the band choice and leaves LTE alone: bands set before it would be set twice.
            if (lteLock != null) return lteLock
        }
        // Shannon holds an NR SA lock through its band choice: NR only, the lock's band (otherwise it reports other
        // bands in a connection and is handed over). With the template's NR cell locked, a list narrowed to that band
        // or emptied, and NR only, come from the lock; restoring them would release the cell.
        val lockBand = if (every) null else heldNrBand(state)
        fun lockMade(family: BandFamily, wanted: Set<Int>): Boolean =
            lockBand != null && state.allowed(family).let { it.isEmpty() || it == setOf(lockBand) && lockBand in wanted }
        val bands = LinkedHashMap<BandFamily, Set<Int>>()
        for (family in state.families.sortedBy { BAND_ORDER.indexOf(it) }) {
            if (every) {
                if (bandsFor(family)?.isEmpty() == true) continue
            } else if (!relevant(family, technologies)) continue
            val hardware = state.hardware[family].orEmpty()
            val wanted = bandsFor(family)?.intersect(hardware)?.takeIf { it.isNotEmpty() } ?: state.open(family)
            if (wanted.isNotEmpty() && state.allowed(family) != wanted && !lockMade(family, wanted)) bands[family] = wanted
        }
        val mode = if (Rat.NR in technologies && state.nrModeSettable) {
            val wanted = nrMode ?: NrMode.BOTH
            // Without a mode in the template, keep the modem's own (a phone may hold a SIM to NSA itself).
            val off = if (nrMode == null) state.modeForced && state.nrMode != NrMode.BOTH else state.nrMode != wanted || state.nrModeText != null
            wanted.takeIf { off }
        } else {
            null
        }
        val held = state.technologies intersect state.available
        val technologiesOff = held != technologies && !(lockBand != null && held == setOf(Rat.NR) && Rat.NR in technologies)
        val choice = bands.size + (if (mode != null) 1 else 0) + (if (technologiesOff) 1 else 0)
        if (state.choiceAtOnce && !every && lockBand == null && choice > 0) {
            // Each of them alone has the modem look for a network anew. The network with them, unless a cell lock follows.
            val network = if (cellsCommand(state) == null && nrCellsCommand(state) == null) plmnCommand(state) as? ForcingCommand.LockPlmn else null
            if (choice > 1 || network != null) {
                if (usage != null && state.usage != null && state.usage != usage) return ForcingCommand.Usage(usage)
                return ForcingCommand.Choice(technologies, bands, mode, network)
            }
        }
        bands.entries.firstOrNull()?.let { (family, wanted) -> return ForcingCommand.Bands(family, wanted) }
        if (mode != null) return ForcingCommand.Mode(mode)
        // Usage before technologies: a voice-centric phone limited to NR SA without voice would leave 5G before it
        // becomes data-centric. After bands and mode, since it may drop service for a few seconds (Shannon reattaches).
        if (usage != null && state.usage != null && state.usage != usage) return ForcingCommand.Usage(usage)
        if (technologiesOff) return ForcingCommand.Technologies(technologies)
        // Cells after the rest (locking to a cell not heard also drops service). A Shannon LTE lock rewrites the band
        // choice, which is then set again. NR cell after LTE.
        cellsCommand(state)?.let { return it }
        nrCellsCommand(state)?.let { return it }
        // Network last: locked to one that refuses the SIM, the phone has only limited service.
        return plmnCommand(state)
    }

    /** The network command [state] still needs for [plmn]; null when none. */
    private fun plmnCommand(state: Forcing): ForcingCommand? = when {
        plmn == null -> null
        !plmn.manual -> ForcingCommand.ReleasePlmn.takeIf { state.plmn?.manual == true }
        else -> ForcingCommand.LockPlmn(plmn.mcc, plmn.mnc, plmn.mncDigits).takeIf { state.plmn?.holds(plmn) != true }
    }

    /**
     * This template as applied over [state] in place of the templates among [others] that hold it: the cell locks,
     * network and usage setting they set and this one leaves as it is are released, as if cleared first. Without such
     * a template (a lock set by hand) all is left as it is.
     */
    fun after(others: List<ForcingPreset>, state: Forcing): ForcingPreset {
        val before = others.filter { it.id != id && it.heldBy(state) }
        if (before.isEmpty()) return this
        return copy(
            cells = cells ?: emptyList<CellLock>().takeIf { before.any { !it.cells.isNullOrEmpty() } },
            nrCells = nrCells ?: emptyList<CellLock>().takeIf { before.any { !it.nrCells.isNullOrEmpty() } },
            plmn = plmn ?: PlmnLock(false, 0, 0).takeIf { before.any { it.plmn != null } },
            usage = usage ?: state.usageBefore?.takeIf { state.usageForced && before.any { it.usage != null } },
        )
    }

    /**
     * Applies the template from [start], one change at a time through [force], each computed from the modem's answer
     * to the previous one; [onStep] is called before each is sent. Stops at the first failure, or when a change is
     * answered with the same state (not taken); earlier changes are then rolled back to [start] ([PresetResult.undone]
     * when that succeeded). [settle] ends the changes, however they went, where [force] left a modem restart to it; true
     * when it restarted the modem.
     */
    suspend fun applyFrom(start: Forcing, force: suspend (ForcingCommand) -> ForcingResult, settle: (suspend () -> Boolean)? = null, onStep: (ForcingCommand) -> Unit = {}): PresetResult {
        var restarted = false
        val result = try {
            changeFrom(start, force, onStep)
        } finally {
            // A page closed midway must not leave the locks waiting.
            if (settle != null) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { restarted = settle() }
        }
        return if (restarted) PresetResult(result.state?.copy(lockPending = false), result.error, result.note, result.undone, result.changes) else result
    }

    private suspend fun changeFrom(start: Forcing, force: suspend (ForcingCommand) -> ForcingResult, onStep: (ForcingCommand) -> Unit): PresetResult {
        missing(start)?.let { return PresetResult(start, it.ifEmpty { "nothing to hold" }, null) }
        val done = steps(start, force, onStep)
        if (done.error == null || done.changes == 0) return done
        // A GSM or 3G lock released on the way comes back last, over the choice its release restored: over the narrowed
        // one of [start], its next release would leave the SIM on that technology alone.
        val base = done.freed ?: start
        // Nothing was forced before: clear all, which also returns the NR mode to the modem (on Shannon, a mode set by
        // name stays user-set and is reported as manual on the other SIM too).
        val now = done.state ?: start
        val back = if (!base.any) {
            onStep(ForcingCommand.ClearAll(now))
            val result = force(ForcingCommand.ClearAll(now))
            PresetResult(result.state, result.error, result.note)
        } else {
            of(base, exact = true).steps(now, force, onStep, every = true)
        }
        var state = back.state ?: done.state
        var failed = back.error != null
        if (!failed && done.freed != null) for (lock in olderLocks(start)) {
            onStep(lock)
            val result = force(lock)
            state = result.state ?: state
            failed = failed || result.error != null || result.state?.cells(lock.rat).isNullOrEmpty()
        }
        return PresetResult(state, done.error, done.note, undone = !failed)
    }

    /** The commands that set the GSM and 3G locks [state] holds. */
    private fun olderLocks(state: Forcing): List<ForcingCommand.LockCellOf> = listOf(Rat.WCDMA, Rat.GSM).mapNotNull { rat ->
        val held = state.cells(rat).orEmpty()
        val first = held.firstOrNull() ?: return@mapNotNull null
        val gsm = state.allowed(BandFamily.GSM)
        ForcingCommand.LockCellOf(
            rat, first.earfcn, first.pci.takeIf { it >= 0 }, pcs1900 = rat == Rat.GSM && first.earfcn in 512..810 && 1900 in gsm && 1800 !in gsm,
            more = held.drop(1).map { it.earfcn }, stay = rat == Rat.WCDMA && state.wcdmaStay == true,
        )
    }

    private suspend fun steps(start: Forcing, force: suspend (ForcingCommand) -> ForcingResult, onStep: (ForcingCommand) -> Unit, every: Boolean = false): PresetResult {
        var state = start
        var last: ForcingCommand? = null
        var note: String? = null
        var changes = 0
        var freed: Forcing? = null
        repeat(MAX_STEPS) {
            val next = next(state, every) ?: return PresetResult(state, null, note, changes = changes)
            if (next == last) return PresetResult(state, next.describe(), note, changes = changes, freed = freed)
            onStep(next)
            val result = force(next)
            result.note?.let { note = it }
            val now = result.state
            // A network that refuses the SIM or is not found: the lock is still made (Android keeps the choice) and
            // limited service is intended, so it is neither undone nor reported.
            val refusedButHeld = next is ForcingCommand.LockPlmn && result.error != null &&
                now?.plmn?.let { it.manual && it.mcc == next.mcc && it.mnc == next.mnc } == true
            if (now == null || result.error != null && !refusedButHeld) {
                return PresetResult(now ?: state, result.error ?: "no answer", note, changes = changes + (if (now != null && now != state) 1 else 0), freed = freed)
            }
            if (now != state) changes++
            if (next is ForcingCommand.ReleaseCellOf) freed = now
            state = now
            last = next
        }
        return PresetResult(state, next(state, every)?.describe(), note, changes = changes, freed = freed)
    }

    /**
     * Release of a cell lock [state] holds that the template leaves as it is ([cells] or [nrCells] null) but rules out:
     * the lock's technology is not among [technologies], or its band not among the template's; a GSM or 3G lock by its
     * technology alone. A Shannon LTE lock writes "LTE, all bands" into the band choice, and LTE cannot be emptied under
     * it. Before the bands, since a Shannon release puts back the band choice from before the lock. Null when there is
     * none.
     */
    private fun strayLock(state: Forcing, technologies: Set<Rat>): ForcingCommand? {
        if (cells == null) state.lteCells?.firstOrNull()?.let { lock ->
            val band = com.efira.app.modem.qc.lteBandForEarfcn(lock.earfcn)
            val bands = bandsFor(BandFamily.LTE)?.takeIf { it.isNotEmpty() }
            if (Rat.LTE !in technologies || band != null && bands != null && band !in bands) return ForcingCommand.ReleaseCells
        }
        if (nrCells == null) state.nrCells?.firstOrNull()?.let { lock ->
            val band = com.efira.app.modem.qc.nrBandForArfcn(lock.earfcn.toLong(), state.hardware[BandFamily.NR_SA] ?: state.hardware[BandFamily.NR].orEmpty())
            val bands = bandsFor(BandFamily.NR_SA)?.takeIf { it.isNotEmpty() }
            if (Rat.NR !in technologies || band != null && bands != null && band !in bands) return ForcingCommand.ReleaseNrCell
        }
        // Templates name no GSM or 3G lock; one stays only while its technology does.
        for (rat in listOf(Rat.WCDMA, Rat.GSM)) if (!state.cells(rat).isNullOrEmpty() && rat !in technologies) return ForcingCommand.ReleaseCellOf(rat)
        return null
    }

    /** The cell lock command [state] still needs for [cells]; null when none. */
    private fun cellsCommand(state: Forcing): ForcingCommand? {
        val wanted = cells ?: return null
        val held = state.lteCells ?: return null
        if (wanted.isEmpty()) return if (held.isEmpty() && state.lteCellText == null) null else ForcingCommand.ReleaseCells
        val earfcn = wanted.first().earfcn
        // Without PCI locks (Android's radio HAL) only the channel is locked; otherwise up to maxCells PCIs.
        val pcis = if (state.pciLock) wanted.map { it.pci }.filter { it >= 0 }.distinct().take(state.maxCells) else emptyList()
        val lock = if (pcis.isEmpty()) listOf(CellLock(earfcn, -1)) else pcis.map { CellLock(earfcn, it) }
        val same = if (state.pciLock) held.toSet() == lock.toSet() else held.map { it.earfcn }.toSet() == setOf(earfcn)
        return if (same) null else ForcingCommand.LockCells(earfcn, pcis)
    }

    /** The NR lock command [state] still needs for [nrCells]; null when none. */
    private fun nrCellsCommand(state: Forcing): ForcingCommand? {
        val wanted = nrCells ?: return null
        val held = state.nrCells ?: return null
        if (wanted.isEmpty()) return if (held.isEmpty() && state.nrCell == null) null else ForcingCommand.ReleaseNrCell
        // Without PCI locks (Android's radio HAL) only the channel is locked.
        val lock = wanted.first().let { if (state.pciLock) it else CellLock(it.earfcn, -1) }
        return if (held == listOf(lock)) null else ForcingCommand.LockNrCell(lock.earfcn, lock.pci.takeIf { it >= 0 })
    }

    /** Band of the template's NR cell when [state] already holds that lock; null otherwise. */
    private fun heldNrBand(state: Forcing): Int? {
        val wanted = nrCells?.firstOrNull() ?: return null
        if (state.nrCells.isNullOrEmpty() || nrCellsCommand(state) != null) return null
        return com.efira.app.modem.qc.nrBandForArfcn(wanted.earfcn.toLong(), state.hardware[BandFamily.NR_SA] ?: state.hardware[BandFamily.NR].orEmpty())
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        technologies?.let { set -> put("rats", JSONArray(set.sortedBy { it.ordinal }.map { it.name })) }
        nrMode?.let { put("mode", it.name) }
        val lists = JSONObject()
        for ((family, set) in bands) lists.put(family.name, JSONArray(set.sorted()))
        put("bands", lists)
        plmn?.let { put("plmn", it.toString()) }
        cells?.let { list -> put("cells", JSONArray(list.map { it.toString() })) }
        usage?.let { put("usage", it.name) }
        nrCells?.let { list -> put("nrCells", JSONArray(list.map { it.toString() })) }
    }

    companion object {
        /** Max changes per template before giving up (a modem that keeps undoing one). */
        const val MAX_STEPS = 10

        /** Order of band changes: NR (one list, or SA then NSA), LTE, then older technologies. */
        val BAND_ORDER = listOf(BandFamily.NR, BandFamily.NR_SA, BandFamily.NR_NSA, BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM, BandFamily.CDMA)
        private val SUMMARY_ORDER = BAND_ORDER

        fun ratOf(family: BandFamily): Rat = when (family) {
            BandFamily.LTE -> Rat.LTE
            BandFamily.NR, BandFamily.NR_NSA, BandFamily.NR_SA -> Rat.NR
            BandFamily.WCDMA -> Rat.WCDMA
            BandFamily.GSM -> Rat.GSM
            BandFamily.CDMA -> Rat.CDMA
        }

        /**
         * True when the band list's technology is in use. NR NSA also needs LTE (Shannon empties it together with LTE
         * and refuses it without). CDMA bands apply to both CDMA and 1xEV.
         */
        fun relevant(family: BandFamily, technologies: Set<Rat>): Boolean = when (family) {
            BandFamily.CDMA -> Rat.CDMA in technologies || Rat.EVDO in technologies
            BandFamily.NR_NSA -> Rat.NR in technologies && Rat.LTE in technologies
            else -> ratOf(family) in technologies
        }

        fun fromJson(json: JSONObject): ForcingPreset? {
            val id = json.optString("id").ifEmpty { return null }
            val rats = json.optJSONArray("rats")?.let { list -> (0 until list.length()).mapNotNull { runCatching { Rat.valueOf(list.optString(it)) }.getOrNull() }.toSet() }
            val mode = json.optString("mode").takeIf { it.isNotEmpty() }?.let { runCatching { NrMode.valueOf(it) }.getOrNull() }
            val lists = json.optJSONObject("bands")
            val bands = BandFamily.entries.mapNotNull { family ->
                lists?.optJSONArray(family.name)?.let { list -> family to (0 until list.length()).map { list.optInt(it) }.toSet() }
            }.filter { it.second.isNotEmpty() }.toMap()
            val plmn = json.optString("plmn").takeIf { it.isNotEmpty() }?.let(PlmnLock::parse)
            val cells = json.optJSONArray("cells")?.let { list -> (0 until list.length()).mapNotNull { parseCell(list.optString(it)) } }
            val usage = json.optString("usage").takeIf { it.isNotEmpty() }?.let { name -> UsageSetting.entries.firstOrNull { it.name == name } }
            val nrCells = json.optJSONArray("nrCells")?.let { list -> (0 until list.length()).mapNotNull { parseCell(list.optString(it)) } }
            return ForcingPreset(id, json.optString("name"), rats?.takeIf { it.isNotEmpty() }, mode, bands, plmn, cells, usage, nrCells)
        }

        fun newId(): String = UUID.randomUUID().toString()

        /** Parses [CellLock.toString] ("350 / 207"; "350" = the whole channel); null when invalid. */
        fun parseCell(text: String): CellLock? {
            val parts = text.split('/').map { it.trim() }
            val earfcn = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return when (parts.size) {
                1 -> CellLock(earfcn, -1)
                2 -> parts[1].toIntOrNull()?.takeIf { it >= 0 }?.let { CellLock(earfcn, it) }
                else -> null
            }
        }

        /**
         * The SIM's current forcing as an unnamed template: the start for a new one and the rollback target for a
         * failed one ([exact]: keeps emptied lists).
         */
        fun of(state: Forcing, exact: Boolean = false): ForcingPreset = ForcingPreset(
            id = "",
            name = "",
            technologies = (state.technologies intersect state.available).takeIf { state.technologiesForced && it.isNotEmpty() },
            nrMode = state.nrMode.takeIf { state.modeForced && it != NrMode.BOTH && state.nrModeText == null },
            bands = state.families.filter(state::forced).associateWith(state::allowed).filterValues { exact || it.isNotEmpty() },
            plmn = state.plmn?.takeIf { it.manual },
            // A lock the modem reports only as text cannot be set again; leave it.
            cells = state.lteCells?.takeIf { if (exact) state.lteCellText == null else it.isNotEmpty() },
            nrCells = state.nrCells?.takeIf { if (exact) state.nrCell == null else it.isNotEmpty() },
            // The phone's own setting (tablets are data-centric by default) is not a forcing; a rollback restores it.
            usage = state.usage?.takeIf { exact || state.usageForced },
        )
    }
}

/**
 * Result of applying a template: modem state, error, note from the access path. [undone]: it failed part way and its
 * changes were rolled back. [changes]: how many changes the modem took. [freed]: the state right after the template let
 * go of a GSM or 3G lock; null when it did not.
 */
class PresetResult(
    val state: Forcing?, val error: String?, val note: String?, val undone: Boolean = false, internal val changes: Int = 0, internal val freed: Forcing? = null,
)

/** Forcing templates saved on the phone, shared by both SIMs; [STARTERS] until the list is first edited. */
class ForcingPresets private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("modem_forcing_presets", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(read())

    val all: StateFlow<List<ForcingPreset>> get() = state

    fun save(preset: ForcingPreset) {
        val list = state.value
        val at = list.indexOfFirst { it.id == preset.id }
        write(if (at < 0) list + preset else list.toMutableList().also { it[at] = preset })
    }

    fun delete(id: String) = write(state.value.filterNot { it.id == id })

    private fun write(list: List<ForcingPreset>) {
        state.value = list
        prefs.edit().putString(KEY, JSONArray(list.map { it.toJson() }).toString()).apply()
    }

    private fun read(): List<ForcingPreset> {
        val saved = prefs.getString(KEY, null) ?: return STARTERS
        val list = runCatching { JSONArray(saved) }.getOrNull() ?: return STARTERS
        return (0 until list.length()).mapNotNull { index -> list.optJSONObject(index)?.let(ForcingPreset::fromJson) }
    }

    companion object {
        private const val KEY = "presets"

        val STARTERS = listOf(
            ForcingPreset("starter-sa-n78", "", setOf(Rat.NR), NrMode.SA, mapOf(BandFamily.NR to setOf(78))),
            ForcingPreset("starter-nsa", "", setOf(Rat.LTE, Rat.NR), NrMode.NSA, emptyMap()),
            ForcingPreset("starter-lte", "", setOf(Rat.LTE), null, emptyMap()),
        )

        @Volatile
        private var instance: ForcingPresets? = null

        fun of(context: Context): ForcingPresets =
            instance ?: synchronized(this) { instance ?: ForcingPresets(context.applicationContext).also { instance = it } }
    }
}
