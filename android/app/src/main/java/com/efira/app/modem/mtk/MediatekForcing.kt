package com.efira.app.modem.mtk

import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.ClearSteps
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NrMode
import com.efira.app.modem.Rat
import java.io.IOException

/**
 * Forcing on a MediaTek modem through its own AT commands (MediatekAt) over whatever reaches the SIM's side of it:
 * with root the helper's channel (efira-mtkd, /dev/radio/pttynwcmd on a Helio), without root telephony's OEM request
 * as the shell user (Shizuku, modem/shizuku/ShellCalls.mtkAt). [at] sends one command and returns the answer's lines
 * without the final OK, or throws with the modem's error. One instance per channel: what the modem reports about
 * itself (band commands, hardware, lock form) is queried once.
 *
 * On a Helio A22 (MT6761) technologies, the LTE band lock and the cell lock apply and read back. The cell lock held
 * in idle; sent without the lock mode, it let a handover in a connection move the phone. LTE and NR locks always
 * carry the connected-mode mode (MediatekAt), although `+EMMCHLCK=?` lists only five fields there and on an MT6899;
 * untested on LR12A. The same lock holds a GSM or 3G cell
 * (GSM only as a bare channel, the modem refuses it with a BSIC; 3G accepted with and without a code). A phone on GSM
 * moved to the locked channel within 10 s; one on LTE kept LTE until its SIM re-registered, then stayed on the locked
 * channel with every technology allowed, and returned to LTE 8 s after release. Re-sending the current technologies
 * moved it only two times of five, so the SIM is re-registered instead. Its aggregation switch reads off by itself;
 * on LTE the modem accepts the command and changes nothing, on GSM both on and off applied at once.
 *
 * [tensor]: a Pixel's MediaTek modem, whose bands use their own form (TensorBands) and whose cell lock is offered only
 * where the modem itself names its form.
 */
class MediatekForcing(private val tensor: TensorBands? = null, private val at: (String) -> String) {
    /** True if the modem accepts the extended band command; queried once. */
    private var extended: Boolean? = null
    private var hardware: Map<BandFamily, Set<Int>>? = null

    /** The lock's technologies as the modem reports them (`+EMMCHLCK=?`); queried once. */
    private var lockActs: Set<Int>? = null

    /** True if [lockActs] is the modem's own answer, not a fallback for one that didn't say. */
    private var lockSaid = false

    /**
     * Whether the modem refused an LTE or NR lock with its mode ([MediatekAt.HELD_IN_CONNECTION]), for a cell and
     * separately for a whole channel (written with −1 for the cell): such locks are then sent without it.
     */
    private var modeRefused = false
    private var channelModeRefused = false

    /** True if [lastLock] went without its mode (refused with it): the modem then holds it as it last held a lock. */
    private var lastWithoutMode = false

    /** GSM / 3G technologies whose lock this modem takes only as a bare channel (no cell code); learnt on refusal. */
    private val bare = HashSet<Int>()

    /** The aggregation switch before the first change from here; null while it is as the phone had it. */
    private var aggregationBefore: Boolean? = null

    /** The cell lock last set from here (the modem may not answer `+EMMCHLCK?`). */
    private var lastLock: Triple<Int, Int, Int>? = null

    private fun lockActs(): Set<Int> = lockActs ?: run {
        val said = runCatching { MediatekAt.lockActs(at("AT+EMMCHLCK=?")) }.getOrNull()
        lockSaid = said != null
        said ?: setOf(MediatekAt.ACT_GSM, MediatekAt.ACT_WCDMA, MediatekAt.ACT_LTE, MediatekAt.ACT_NR)
    }.also { lockActs = it }

    /**
     * Sends a lock. LTE and NR locks carry the mode that holds them in a connection too (otherwise a handover moves
     * the phone off), whatever `+EMMCHLCK=?` lists; if the modem refuses, the lock is resent without it and
     * [modeRefused] is remembered. GSM and 3G locks have no mode and end with the cell's code; if refused, the bare
     * channel is sent from then on.
     */
    private fun lock(act: Int, channel: Int, cell: Int?, second: Int = 0) {
        lockActs()
        if (act == MediatekAt.ACT_GSM || act == MediatekAt.ACT_WCDMA) {
            var code = cell.takeUnless { act in bare }
            try {
                at(MediatekAt.lock(act, channel, code, mode = null, second = second))
            } catch (refused: IOException) {
                if (code == null) throw refused
                at(MediatekAt.lock(act, channel, null, mode = null, second = second))
                bare += act
                code = null
            }
            lastLock = Triple(act, channel, code ?: -1)
            lastWithoutMode = false
            return
        }
        var mode = MediatekAt.HELD_IN_CONNECTION.takeUnless { if (cell == null) channelModeRefused else modeRefused }
        try {
            at(MediatekAt.lock(act, channel, cell, mode))
        } catch (refused: IOException) {
            if (mode == null) throw refused
            at(MediatekAt.lock(act, channel, cell, mode = null))
            if (cell == null) channelModeRefused = true else modeRefused = true
            mode = null
            ModemJournal.add("MediaTek: the modem refused the lock held in a connection too (${refused.message}); it went without that, as the modem last held a lock")
        }
        lastLock = Triple(act, channel, cell ?: -1)
        lastWithoutMode = mode == null
    }

    /**
     * [IDLE_ONLY] when the held LTE or NR [lock] may not hold in a connection: the modem's answer ([reply]) gives mode
     * 0, or gives none and the lock went without one. Null where it holds or it's unknown.
     */
    private fun connectionNote(lock: Triple<Int, Int, Int>?, reply: String?): String? {
        if (lock == null || (lock.first != MediatekAt.ACT_LTE && lock.first != MediatekAt.ACT_NR)) return null
        val mode = reply?.let(MediatekAt::lockModeOf)
        val idleOnly = if (mode != null) mode == 0 else lock == lastLock && lastWithoutMode
        return if (idleOnly) IDLE_ONLY else null
    }

    /** The modem's aggregation switch; null where it has none (or doesn't answer). */
    fun aggregation(): Boolean? = runCatching { MediatekAt.aggregationOf(at(MediatekAt.AGGREGATION)) }.getOrNull()

    /**
     * Restores the aggregation switch where it was changed from here, ignoring a refusal; a phone may keep it off by
     * itself, so it isn't simply turned on.
     */
    fun aggregationBack() {
        runCatching { restoreAggregation() }
    }

    /** [aggregationBack], throwing when the modem refuses; forgotten either way. */
    private fun restoreAggregation() {
        val before = aggregationBefore ?: return
        aggregationBefore = null
        at(MediatekAt.aggregation(before))
    }

    /**
     * The GSM or 3G cell lock (empty list: none held) where this modem names the technology among its lock's and has
     * bands of it; null where such a lock isn't offered.
     */
    private fun olderCells(act: Int, family: BandFamily, acts: Set<Int>, hardware: Map<BandFamily, Set<Int>>, lock: Triple<Int, Int, Int>?): List<CellLock>? =
        if (act in acts && !hardware[family].isNullOrEmpty()) lock?.takeIf { it.first == act }?.let { listOf(CellLock(it.second, it.third)) } ?: emptyList() else null

    private fun extended(): Boolean = extended ?: runCatching { at("AT+EPBSEH=?"); true }.getOrDefault(false).also { extended = it }

    /** True if the old band command goes out with all eight LTE words: the modem lists bands past B64 with it. */
    private var allWords = false

    private fun hardware(): Map<BandFamily, Set<Int>> = hardware ?: run {
        val ext = extended()
        val reply = runCatching { at(if (ext) "AT+EPBSEH=?" else "AT+EPBSE=?") }.getOrNull()
        val said = reply?.let { runCatching { MediatekAt.bands(it, ext) }.getOrNull() }
        allWords = !ext && reply != null && MediatekAt.numbersOf(reply) > 5 && said?.get(BandFamily.LTE).orEmpty().any { it > 64 }
        // Families the modem names empty, or doesn't name, get the usual lists.
        MediatekAt.DEFAULT_HARDWARE.mapValues { (family, usual) -> said?.get(family)?.takeIf { it.isNotEmpty() } ?: usual }
            .filterKeys { it != BandFamily.NR || ext }
    }.also { hardware = it }

    /**
     * A read whose answer may come empty: right after a write a Helio A22 once answered `AT+EPBSE?` with a bare
     * OK, which would read as "no lock", every band allowed. Retried after a moment.
     */
    private fun <T> answered(command: String, parse: (String) -> T?): T? {
        for (attempt in 0 until 3) {
            runCatching { parse(at(command)) }.getOrNull()?.let { return it }
            Thread.sleep(300)
        }
        return null
    }

    /** The modem's hardware bands as it reported them (the usual ones where it didn't). */
    fun hardwareBands(): Map<BandFamily, Set<Int>> = hardware()

    /** The bands the modem may use now; null when it doesn't say. */
    fun bandsNow(): Map<BandFamily, Set<Int>>? {
        val ext = extended()
        return answered(if (ext) "AT+EPBSEH?" else "AT+EPBSE?") { MediatekAt.bands(it, ext) }
    }

    /**
     * The cell lock as the modem reports it now ((technology, channel, PCI or −1), null for none), and whether it
     * supports the query at all (a modem that answers with an error takes no such lock either).
     */
    fun cellLock(): Pair<Triple<Int, Int, Int>?, Boolean> =
        runCatching { MediatekAt.lockOf(at("AT+EMMCHLCK?")) to true }.getOrElse { null to false }

    /** Allows every hardware band, in one command. */
    fun openBands() {
        val hardware = hardware()
        at(MediatekAt.bandCommand(hardware, extended(), allWords))
    }

    /** [read] on a Pixel's MediaTek modem. */
    private fun readTensor(tensor: TensorBands): Forcing {
        val bands = tensor.read()
        val technologies = answered("AT+ERAT?", MediatekAt::technologies)
        // A technology the phone itself disables (2G off in its settings) is not offered, nor counted as forcing.
        val own = (tensor.technologiesBefore ?: technologies)?.takeIf { Rat.LTE in it || Rat.NR in it }
        val hardware = bands.listed.filterKeys { own == null || RATS.getValue(it) in own }
        val acts = tensorLockActs().orEmpty()
        val reply = if (acts.isEmpty()) null else runCatching { at("AT+EMMCHLCK?") }.getOrNull()
        val lock = if (acts.isEmpty()) null else reply?.let(MediatekAt::lockOf) ?: lastLock
        fun cells(act: Int) = if (act in acts) lock?.takeIf { it.first == act }?.let { listOf(CellLock(it.second, it.third)) } ?: emptyList() else null
        val state = Forcing(
            technologies = emptySet(), bands = bands.now, nrMode = NrMode.BOTH, hardware = hardware, own = bands.own,
            lteCells = cells(MediatekAt.ACT_LTE), nrCell = null, maxCells = 1, pciOptional = true, nrModeForced = false,
            nrCells = cells(MediatekAt.ACT_NR), nrModeSettable = false,
            gsmCells = olderCells(MediatekAt.ACT_GSM, BandFamily.GSM, acts, hardware, lock),
            wcdmaCells = olderCells(MediatekAt.ACT_WCDMA, BandFamily.WCDMA, acts, hardware, lock),
            note = connectionNote(lock, reply),
        )
        return state.copy(technologies = technologies ?: state.available)
    }

    private var tensorLockAsked = false

    /** A Pixel's own answer on the cell lock; null where it takes none. Asked until answered (a refusal counts). */
    private fun tensorLockActs(): Set<Int>? {
        if (!tensorLockAsked) {
            val reply = runCatching { at("AT+EMMCHLCK=?") }
            lockActs = reply.getOrNull()?.let(MediatekAt::lockActs)
            lockSaid = lockActs != null
            tensorLockAsked = reply.isSuccess || "ERROR" in reply.exceptionOrNull()?.message.orEmpty()
        }
        return lockActs
    }

    /** The technologies on a Pixel: the state before the first change is kept, as its bands are. */
    private fun technologies(tensor: TensorBands, wanted: Set<Rat>) {
        val now = answered("AT+ERAT?", MediatekAt::technologies) ?: throw IOException("AT+ERAT?: no answer")
        val before = tensor.technologiesBefore ?: now.also { tensor.technologiesBefore = it }
        if (wanted != now) technologies(wanted)
        if (wanted == before) tensor.technologiesBefore = null
    }

    /** What the SIM's side is restricted to now. */
    fun read(): Forcing {
        if (tensor != null) return readTensor(tensor)
        val ext = extended()
        val hardware = hardware()
        val technologies = answered("AT+ERAT?", MediatekAt::technologies)
        val bands = answered(if (ext) "AT+EPBSEH?" else "AT+EPBSE?") { MediatekAt.bands(it, ext) }
        val reply = runCatching { at("AT+EMMCHLCK?") }.getOrNull()
        val lock = reply?.let(MediatekAt::lockOf) ?: lastLock
        val older = lockActs().takeIf { lockSaid }.orEmpty()
        val available = buildSet {
            if (!hardware[BandFamily.GSM].isNullOrEmpty()) add(Rat.GSM)
            if (!hardware[BandFamily.WCDMA].isNullOrEmpty()) add(Rat.WCDMA)
            if (!hardware[BandFamily.LTE].isNullOrEmpty()) add(Rat.LTE)
            if (!hardware[BandFamily.NR].isNullOrEmpty()) add(Rat.NR)
        }
        return Forcing(
            technologies = technologies ?: available,
            bands = bands ?: hardware,
            nrMode = NrMode.BOTH,
            hardware = hardware,
            lteCells = lock?.takeIf { it.first == MediatekAt.ACT_LTE }?.let { listOf(CellLock(it.second, it.third)) } ?: emptyList(),
            nrCell = null,
            maxCells = 1,
            pciOptional = true,
            nrModeForced = false,
            // An NR lock only where the modem lists NR among the lock's technologies.
            nrCells = if (MediatekAt.ACT_NR in lockActs()) lock?.takeIf { it.first == MediatekAt.ACT_NR }?.let { listOf(CellLock(it.second, it.third)) } ?: emptyList() else null,
            // A GSM or 3G lock only where the modem itself reported its lock supports them; others aren't tried.
            gsmCells = olderCells(MediatekAt.ACT_GSM, BandFamily.GSM, older, hardware, lock),
            wcdmaCells = olderCells(MediatekAt.ACT_WCDMA, BandFamily.WCDMA, older, hardware, lock),
            aggregation = aggregation(),
            note = connectionNote(lock, reply),
        )
    }

    /** Sets the technologies, keeping the modem's own preference where it is still among them. */
    private fun technologies(technologies: Set<Rat>) {
        val preferred = runCatching { MediatekAt.preferred(at("AT+ERAT?")) }.getOrNull()
        at(MediatekAt.erat(technologies, preferred))
    }

    fun apply(command: ForcingCommand) {
        when (command) {
            is ForcingCommand.Technologies -> if (tensor != null) technologies(tensor, command.technologies) else technologies(command.technologies)
            is ForcingCommand.Bands -> {
                if (tensor != null) return tensor.set(command.family, command.bands)
                val ext = extended()
                // The other families as they are now (an empty answer would reset them to every band).
                val now = answered(if (ext) "AT+EPBSEH?" else "AT+EPBSE?") { MediatekAt.bands(it, ext) } ?: hardware()
                val family = if (command.family == BandFamily.NR_SA || command.family == BandFamily.NR_NSA) BandFamily.NR else command.family
                hardware()
                at(MediatekAt.bandCommand(now + (family to command.bands), ext, allWords))
            }
            is ForcingCommand.LockCells -> {
                lock(MediatekAt.ACT_LTE, command.earfcn, command.pcis.firstOrNull())
            }
            is ForcingCommand.LockNrCell -> {
                if (MediatekAt.ACT_NR !in lockActs()) throw IOException("MediaTek: this modem has no NR lock")
                lock(MediatekAt.ACT_NR, command.arfcn, command.pci)
            }
            is ForcingCommand.LockCellOf -> {
                val act = when (command.rat) {
                    Rat.GSM -> MediatekAt.ACT_GSM
                    Rat.WCDMA -> MediatekAt.ACT_WCDMA
                    else -> throw IOException("MediaTek: an ${command.rat.label} cell has a lock of its own")
                }
                if (act !in lockActs()) throw IOException("MediaTek: this modem has no ${command.rat.label} lock")
                lock(act, command.channel, command.code, if (command.pcs1900 && act == MediatekAt.ACT_GSM) 1 else 0)
                // Where the modem reports locks, a lock it accepted but doesn't hold is released.
                val (held, tells) = cellLock()
                if (tells && held?.first != act) {
                    runCatching { at(MediatekAt.UNLOCK) }
                    lastLock = null
                    throw IOException("MediaTek: the modem took the ${command.rat.label} lock and does not hold it")
                }
            }
            // One lock for every technology.
            ForcingCommand.ReleaseCells, ForcingCommand.ReleaseNrCell, is ForcingCommand.ReleaseCellOf -> {
                at(MediatekAt.UNLOCK)
                lastLock = null
            }
            is ForcingCommand.BlockGsm, is ForcingCommand.BlockLte -> throw IOException("MediaTek: this modem has no list of cells or channels to avoid")
            is ForcingCommand.Choice -> throw IOException("MediaTek: technologies, bands and mode are set one by one")
            is ForcingCommand.Aggregation -> {
                val before = aggregation()
                at(MediatekAt.aggregation(command.on))
                // A modem may accept the command and change nothing: a Helio A22 does while on LTE.
                val now = aggregation()
                if (now != null && now != command.on) {
                    throw IOException("MediaTek: the modem took the switch and still says " + (if (now) "on" else "off") + " — some change it only off LTE (on 2G, in airplane mode) or when they restart")
                }
                when {
                    aggregationBefore == command.on -> aggregationBefore = null
                    aggregationBefore == null && before != null && before != command.on -> aggregationBefore = before
                }
            }
            is ForcingCommand.ClearAll -> {
                val tensor = tensor
                // Every step is tried, and every refusal reported together.
                val steps = ClearSteps()
                if (tensor != null) {
                    // Only what changed is restored, bands last: the modem isn't told anything it already holds.
                    tensor.technologiesBefore?.let { before -> steps.run("Network type") { technologies(tensor, before) } }
                    if (command.state.cellForced) steps.run("Cell lock") { at(MediatekAt.UNLOCK); lastLock = null }
                    steps.run("Bands") { tensor.restore() }
                } else {
                    // The lock first: the modem then searches once, with nothing held, as technologies and bands come
                    // back, not once for them and again when the lock goes.
                    steps.run("Cell lock") { at(MediatekAt.UNLOCK); lastLock = null }
                    steps.run("Network type") { technologies(command.state.openTechnologies.ifEmpty { setOf(Rat.LTE) }) }
                    steps.run("Bands") { at(MediatekAt.bandCommand(hardware(), extended(), allWords)) }
                }
                if (aggregationBefore != null) steps.run("Carrier aggregation") { restoreAggregation() }
                steps.failure()?.let { throw IOException(it) }
            }
            is ForcingCommand.Mode -> throw IOException("MediaTek: the NR mode is not set from the app")
            is ForcingCommand.LockPlmn, ForcingCommand.ReleasePlmn -> throw IOException("MediaTek: PLMN lock is not available")
            is ForcingCommand.Usage -> throw IOException("MediaTek: the usage setting is not set from the app")
        }
    }

    companion object {
        /** [connectionNote]'s text. */
        const val IDLE_ONLY = "The modem keeps this cell lock only in idle: during a connection the network may hand the phone over to another cell."

        private val RATS = mapOf(BandFamily.GSM to Rat.GSM, BandFamily.WCDMA to Rat.WCDMA, BandFamily.LTE to Rat.LTE, BandFamily.NR to Rat.NR)

        /**
         * An answer to one command through telephony's OEM request (its lines, final result included) as
         * [MediatekForcing] takes it: the lines without the final OK, or an exception with the modem's words.
         */
        fun answerOf(command: String, reply: String): String {
            val lines = reply.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val final = lines.lastOrNull { it == "OK" || it == "ERROR" || it.startsWith("+CME ERROR") || it.startsWith("+CMS ERROR") }
            if (final != "OK") throw IOException("$command: " + lines.joinToString(" ").ifEmpty { "no answer" })
            return lines.filter { it != final }.joinToString("\n")
        }
    }
}
