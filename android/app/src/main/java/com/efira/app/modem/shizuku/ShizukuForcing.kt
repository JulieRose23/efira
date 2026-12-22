package com.efira.app.modem.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.efira.app.R
import com.efira.app.modem.AndroidUsage
import com.efira.app.modem.BandFamily
import com.efira.app.modem.BandRegion
import com.efira.app.modem.CellLock
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.NrMode
import com.efira.app.modem.PlmnLock
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SeenBands
import com.efira.app.modem.SeenChannels
import com.efira.app.modem.SimSlots
import com.efira.app.modem.UsageSetting
import com.efira.app.modem.qc.LTE_BANDS
import com.efira.app.modem.qc.NR_BANDS
import com.efira.app.modem.qc.NR_BANDS_BY_USE
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.nrBandForArfcn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Forcing without root. Shizuku lends the app the shell's identity, and as the shell the app calls telephony directly,
 * with no process of its own: RATs (Android's allowed network types), bands and an LTE or NR channel (the radio HAL's
 * system selection channels), the network (manual selection), EN-DC, NR SA/NSA (Samsung's own control), and modem
 * restart. On MediaTek and Unisoc phones whose telephony forwards AT commands, bands and (MediaTek) a cell with PCI use
 * the modem's own locks instead. Support varies by maker and firmware, so each change is tried in the forms radios
 * accept, the phone is watched afterwards, and the result is reported.
 *
 * MediaTek phones before Android 11 lack the radio HAL's locks and are held by AT commands alone, sent through
 * telephony's OEM request ([MediatekForcing] over [ShellCalls.mtkAt]).
 *
 * Root can lend the shell identity too ([lender]: [RootLender]), on rooted phones whose modem the app can't reach
 * otherwise (Galaxy Shannon, with no engineering menu): the same calls then go through the shell's `service call`.
 *
 * [cells] returns a SIM's cells (slot from 0) as the app reads them: the latest, or (fresh) ones read after the call;
 * null when none came in time.
 */
class ShizukuForcing internal constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val seenBands: SeenBands,
    private val seenChannels: SeenChannels,
    private val cells: suspend (slot: Int, fresh: Boolean) -> List<RadioCell>?,
    private val lender: Lender,
) {
    /** Through Shizuku. */
    constructor(context: Context, scope: CoroutineScope, seenBands: SeenBands, seenChannels: SeenChannels, cells: suspend (slot: Int, fresh: Boolean) -> List<RadioCell>?) :
        this(context, scope, seenBands, seenChannels, cells, ShizukuLender)

    private val context = context.applicationContext

    /** Setup progress of the Shizuku path. */
    enum class Phase {
        /** Android 10: the radio HAL's locks arrived in Android 11. */
        UNSUPPORTED,
        NOT_INSTALLED,

        /** Installed but not started (after a reboot it must be restarted over wireless debugging). */
        NOT_RUNNING,

        /** Running; access not granted yet (or denied). */
        NOT_ALLOWED,

        /** Running and granted: connects without a prompt. */
        IDLE,
        CONNECTING,
        READY,

        /** Granted, but telephony could not be reached; [Status.detail] says why. */
        FAILED,
    }

    data class Status(
        val phase: Phase,
        val detail: String? = null,
        /** The lock backend once ready: Android's radio HAL, or MediaTek or Unisoc AT commands. */
        val backend: String? = null,
        /** Shizuku runs as root (Sui, or started with root). */
        val root: Boolean = false,
    )

    private val statusState = MutableStateFlow(Status(Phase.NOT_INSTALLED))
    val status: StateFlow<Status> get() = statusState

    private val mutex = Mutex()
    private val prefs = context.getSharedPreferences(ShizukuAccess.PREFS, Context.MODE_PRIVATE)
    private val memory = PreferencesMemory(prefs).apply { adopt(context.getSharedPreferences(EARLIER_PREFS, Context.MODE_PRIVATE)) }

    /** Attempts and the phone's responses, newest last, for the debug archive. */
    private val journal = ArrayDeque<String>()

    private fun log(line: String) = synchronized(journal) {
        journal.addLast(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + "  " + line)
        while (journal.size > JOURNAL_LINES) journal.removeFirst()
    }

    private val gate: Gate = lender.gate
    private val radio: PhoneRadio = ShellRadio(gate)
    private val restart = RadioRestart(radio, ::log)
    private val types = TypeForcing(radio)

    /** Android's usage setting works on Shannon; untested on other modems, so not offered there. */
    private val usages = AndroidUsage(context).takeIf { com.efira.app.modem.sec.ShannonSource.likely() }

    private val samsungNr = SamsungNrMode(gate)

    private enum class Kind(val label: String) { ANDROID("Android radio HAL"), MEDIATEK("MediaTek AT"), UNISOC("Unisoc AT") }

    /** How this phone is locked, determined when connecting. */
    private class Way(val kind: Kind, val chip: String, val phone: Phone, val searches: SearchForcing, val at: OemAt?, val mediatek: MediatekWay?) {
        /** A remark to show about this way; null when none. */
        var remark: Remark? = null

        /** The same phone through Android's radio only, for a SIM the modem's commands don't reach. */
        val plain: Way by lazy { if (kind == Kind.ANDROID) this else Way(Kind.ANDROID, chip, phone, searches, null, null) }
    }

    /**
     * The way one SIM is locked. MediaTek commands may go through a telephony call that names no SIM: they then reach
     * the main SIM's side of the modem whichever SIM is asked, so the other SIM uses Android's radio only, never a
     * command that would lock its neighbour.
     */
    private fun sided(way: Way, sim: Sim): Way {
        val at = way.at ?: return way
        if (way.kind != Kind.MEDIATEK || at.namesSim) return way
        val main = com.efira.app.modem.mtk.MediatekSource.mainSlot()
        if (sim.slot == main) return way
        return way.plain.also { it.remark = Remark(R.string.shizuku_mtk_other_sim, main + 1) }
    }

    @Volatile
    private var way: Way? = null

    /**
     * MediaTek before Android 11: the modem's AT commands through telephony's OEM request, as MediaTek's engineering
     * mode sends them (seen on a Helio A22, Android 8.1). Where the request names no SIM it reaches the main SIM's side
     * of the modem, and only that SIM is locked.
     */
    private val mediatekRil: Boolean = lender === ShizukuLender && Build.VERSION.SDK_INT < Build.VERSION_CODES.R && com.efira.app.modem.mtk.MediatekSource.likely()

    /** Per slot: the MediaTek modem's self-description for that SIM (queried once). */
    private val mediatek = HashMap<Int, com.efira.app.modem.mtk.MediatekForcing>()

    init {
        probe()
        // Shizuku started or stopped while the app is open.
        lender.watch { running ->
            if (!running) way = null
            probe()
        }
    }

    private val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || mediatekRil

    /** Shizuku's phase while the phone isn't connected through it. */
    private fun standing(): Phase = lender.standing(context)

    /** Refreshes the phase before connecting; a working connection is left as is. */
    fun probe() {
        val now = statusState.value.phase
        if (now == Phase.CONNECTING || (now == Phase.READY && lender.allowed())) return
        val standing = if (supported) standing() else Phase.UNSUPPORTED
        // Granted and running: a failure stays until retried; otherwise ready to connect.
        val failed = now == Phase.FAILED && standing == Phase.IDLE
        statusState.value = Status(if (failed) Phase.FAILED else standing, detail = statusState.value.detail.takeIf { failed })
    }

    /** True when connecting needs no prompt: Shizuku runs and access was granted before. */
    val connectsQuietly: Boolean get() = supported && lender.allowed()

    /**
     * Connects (Shizuku prompts when access isn't granted yet); null when ready, else why not. Runs in this object's
     * scope, so a caller that leaves, or restarts on the status this sets, doesn't cut it off half way.
     */
    suspend fun connect(): String? = owned { connectLocked() }

    /** Runs [block] under the lock in this object's scope, so cancelling the caller can't stop a change midway. */
    private suspend fun <T> owned(block: suspend () -> T): T = scope.async { mutex.withLock { block() } }.await()

    private suspend fun connectLocked(): String? {
        if (!supported) return context.getString(R.string.shizuku_unsupported)
        if (ready()) return null
        statusState.value = Status(Phase.CONNECTING)
        lender.ask(context)?.let { return fail(it) }
        if (mediatekRil) {
            if (!ShellCalls.mtkAtAvailable) return fail(context.getString(R.string.shizuku_mtk_no_request))
            statusState.value = Status(Phase.READY, backend = MEDIATEK_RIL)
            return null
        }
        val found = try {
            withContext(Dispatchers.IO) { findWay() }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            log("could not connect: ${failure.message}")
            return fail(context.say(failure))
        }
        way = found
        statusState.value = Status(Phase.READY, backend = found.kind.label, root = lender.asRoot())
        return null
    }

    private fun ready(): Boolean = statusState.value.phase == Phase.READY && lender.allowed() && (mediatekRil || way != null)

    private fun fail(reason: String): String {
        val standing = standing()
        statusState.value = Status(if (standing == Phase.IDLE) Phase.FAILED else standing, detail = reason)
        return reason
    }

    /**
     * Detects the modem vendor and picks the lock path: MediaTek or Unisoc AT commands where telephony forwards them,
     * else Android's radio HAL.
     */
    private fun findWay(): Way {
        // Nothing works without the telephony service.
        gate.binder("phone") ?: throw java.io.IOException("the phone has no telephony service")
        val hints = (runCatching { gate.shell("getprop ro.soc.manufacturer; getprop ro.hardware; getprop ro.board.platform; getprop gsm.version.ril-impl") }.getOrDefault("") + " " + Build.HARDWARE)
            .lowercase().replace('\n', ' ')
        val chip = chipOf(hints, com.efira.app.modem.unisoc.UnisocSource.likely())
        val phone = Phone(qualcomm = chip == QUALCOMM, mediatek = chip == MEDIATEK, model = "${Build.MANUFACTURER}.${Build.MODEL}", samsungMenu = SamsungBandMenu.available(context), firmware = Build.FINGERPRINT,
            drops3gChannels = com.efira.app.modem.sec.ShannonNv.pixel)
        val searches = SearchForcing(
            radio, memory, phone,
            sight = { sim, fresh -> cells(sim.slot, fresh) },
            restartRadio = { sim ->
                try {
                    restart.simRadio(sim)
                    null
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Remark(R.string.shizuku_plain, failure.message ?: failure.javaClass.simpleName)
                }
            },
            log = ::log,
            boot = { runCatching { android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT) }.getOrNull() },
            remembered = { sim, rat -> (registered(sim) ?: home(sim))?.let { seenChannels.of(it, rat) }.orEmpty() },
        )
        // Probed only for modems with AT commands: scanning every service takes a while.
        val at = if (chip == MEDIATEK || chip == UNISOC) OemAt(gate, chip == MEDIATEK, { simOf(it).subId }, ::log).takeIf { it.available } else null
        val kind = when {
            at != null && chip == MEDIATEK -> Kind.MEDIATEK
            at != null && chip == UNISOC -> Kind.UNISOC
            else -> Kind.ANDROID
        }
        log("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}: $chip ($hints), held through ${kind.label}" + (at?.name?.let { " ($it)" } ?: ""))
        if (!radio.searchable) log("this Android's telephony has no system selection: bands and channels cannot be locked through it")
        return Way(kind, chip, phone, searches, at, if (kind == Kind.MEDIATEK) MediatekWay({ slot, line -> at!!.send(slot, line) }, memory, phone.model, searches, restart, ::log) else null)
    }

    /** A command's result: the SIM's state read afterwards, the error, and a note on how it went. */
    class Outcome(val state: Forcing?, val error: String?, val note: String?)

    /**
     * Reads a SIM's lock state (slot from 0), applying [command] first if given. When not connected yet, connects only
     * if no prompt would appear ([connect] prompts).
     */
    suspend fun control(slot: Int, command: ForcingCommand?): Outcome {
        val asked = System.currentTimeMillis()
        return owned { controlLocked(slot, command, asked) }
    }

    private fun seconds(since: Long): String = "%.1f s".format(Locale.US, (System.currentTimeMillis() - since) / 1000.0)

    /** [control] once this request's turn comes; [asked] is when it was made, for step timings in the log. */
    private suspend fun controlLocked(slot: Int, command: ForcingCommand?, asked: Long): Outcome = run {
        if (!ready()) {
            if (!connectsQuietly) return Outcome(null, statusLine(), null)
            connectLocked()?.let { return Outcome(null, it, null) }
        }
        if (mediatekRil) return mediatekControl(slot, command)
        val found = way ?: return Outcome(null, statusLine(), null)
        val sim = simOf(slot)
        if (sim.subId < 0) return Outcome(null, context.getString(R.string.shizuku_no_subscription), null)
        val way = sided(found, sim)
        withContext(Dispatchers.IO) {
            var notes = emptyList<Remark>()
            var error: String? = null
            val began = System.currentTimeMillis()
            if (command != null) {
                // The turn may come late while an earlier read or change runs.
                log("SIM ${sim.number}, ${command.describe()}: begun" + if (began - asked >= WAIT_WORTH_SAYING_MS) " after ${seconds(asked)} in line" else "")
                try {
                    notes = apply(way, sim, command)
                    log("SIM ${sim.number}, ${command.describe()}: carried out in ${seconds(began)}")
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    error = context.say(failure)
                    log("SIM ${sim.number}, ${command.describe()}: $error" + ((failure as? Refusal)?.detail?.let { " — $it" } ?: "") + " (after ${seconds(began)})")
                }
            }
            val reading = System.currentTimeMillis()
            val state = try {
                read(way, sim)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                log("SIM ${sim.number} could not be read: ${failure.message}")
                error = error ?: context.say(failure)
                null
            }
            // Plain reads are logged only when slow, as they repeat on every return to the foreground.
            if (command != null) log("SIM ${sim.number}: read after it in ${seconds(reading)}; ${seconds(asked)} from the tap to the answer")
            else if (System.currentTimeMillis() - reading >= SLOW_READ_MS) log("SIM ${sim.number}: a read took ${seconds(reading)}" + if (reading - asked >= WAIT_WORTH_SAYING_MS) ", after ${"%.1f s".format(Locale.US, (reading - asked) / 1000.0)} in line" else "")
            Outcome(state, error, notes.joinToString(" ") { context.say(it) }.ifEmpty { null })
        }
    }

    /** One line on why forcing isn't available yet. */
    private fun statusLine(): String {
        val status = statusState.value
        return status.detail ?: lender.unready(context, status.phase)
    }

    // ── MediaTek before Android 11 ──

    private suspend fun mediatekControl(slot: Int, command: ForcingCommand?): Outcome {
        // Without a SIM index the request reaches only the main SIM's side (persist.radio.simswitch, from 1).
        if (!ShellCalls.mtkBySlot) {
            val main = com.efira.app.modem.mtk.MediatekSource.mainSlot()
            if (slot != main) return Outcome(null, context.getString(R.string.shizuku_mtk_main_only, main + 1), null)
        }
        val forcing = mediatek.getOrPut(slot) {
            com.efira.app.modem.mtk.MediatekForcing { line -> com.efira.app.modem.mtk.MediatekForcing.answerOf(line, ShellCalls.mtkAt(slot, line)) }
        }
        return withContext(Dispatchers.IO) {
            val error = command?.let { runCatching { forcing.apply(it) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } }
            runCatching { Outcome(forcing.read().copy(via = "Shizuku · $MEDIATEK_RIL"), error, null) }
                .getOrElse { Outcome(null, error ?: it.message ?: it.javaClass.simpleName, null) }
        }
    }

    // ── The SIM ──

    /** The SIM in a slot as telephony knows it; subscription −1 when the slot is empty. */
    @SuppressLint("MissingPermission")
    private fun simOf(slot: Int): Sim {
        val manager = context.getSystemService(SubscriptionManager::class.java)
        @Suppress("DEPRECATION")
        val id = SimSlots.subscription(manager, slot)
            // Some systems answer only through the subscription list.
            ?: runCatching { manager?.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == slot }?.subscriptionId }.getOrNull()
            ?: SubscriptionManager.getDefaultSubscriptionId().takeIf { slot == 0 }
        return Sim(slot, id?.takeIf { it >= 0 } ?: -1)
    }

    private fun telephony(sim: Sim): TelephonyManager? = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(sim.subId)

    /** The network the SIM is registered on ("26201"), and its home network. */
    private fun registered(sim: Sim): String? = runCatching { telephony(sim)?.networkOperator }.getOrNull()?.takeIf { it.length >= 5 }
    private fun home(sim: Sim): String? = runCatching { telephony(sim)?.simOperator }.getOrNull()?.takeIf { it.length >= 5 }

    /** Bands offered per RAT through the radio HAL: those the standard defines and this Android can name. */
    private fun known(state: TypeForcing.State, kept: KeptSearches): Map<Rat, List<Int>> = buildMap {
        fun with(rat: Rat, every: List<Int>) = put(rat, (every + kept.bands(rat).orEmpty()).distinct().sorted())
        with(Rat.LTE, EVERY_LTE)
        if (state.hasNr || kept.bands(Rat.NR) != null) with(Rat.NR, EVERY_NR)
        if (Rat.WCDMA !in state.missing || kept.bands(Rat.WCDMA) != null) with(Rat.WCDMA, EVERY_WCDMA)
        if (Rat.GSM !in state.missing || kept.bands(Rat.GSM) != null) with(Rat.GSM, EVERY_GSM)
    }

    /** NR bands for radios that accept only eight: seen on this phone in this region, then used in the SIM's home country. */
    private fun fewNr(sim: Sim): List<Int> {
        val region = home(sim)?.take(3)?.toIntOrNull()?.let(BandRegion::of) ?: BandRegion.EUROPE
        fun byUse(bands: Set<Int>) = NR_BANDS_BY_USE.filter { it in bands && it < FR2_FIRST }
        return (byUse(seenBands.here(BandFamily.NR)) + byUse(region.bands(BandFamily.NR))).distinct().take(SearchForcing.FEW)
    }

    /** UMTS bands listed first when 3G opens with a few: seen on this phone in this region, then used in the SIM's home country. */
    private fun ownWcdma(sim: Sim): List<Int> {
        val region = home(sim)?.take(3)?.toIntOrNull()?.let(BandRegion::of) ?: BandRegion.EUROPE
        return (seenBands.here(BandFamily.WCDMA).sorted() + region.bands(BandFamily.WCDMA).sorted()).distinct()
    }

    // ── Reading ──

    /** Android's band mode page is on the phone (looked up once: reads come often). */
    private val bandMenu: Boolean by lazy { PhoneBandMenu.available(context) }

    private suspend fun read(way: Way, sim: Sim): Forcing {
        val state = types.read(sim)
        val kept = way.searches.kept(sim)
        val seen = cells(sim.slot, false).orEmpty()
        val chosen = radio.chosenNetwork(sim.subId)
        val plmn = when {
            chosen == null -> PlmnLock(false, 0, 0)
            // Manual selection that Android doesn't name: use the registered network.
            else -> (chosen.takeIf { it.length >= 5 } ?: registered(sim))?.let { PlmnLock(true, it.take(3).toIntOrNull() ?: 0, it.drop(3).toIntOrNull() ?: 0, it.length - 3) } ?: PlmnLock(true, 0, 0)
        }
        val enDc = radio.dualConnectivity(sim.subId)?.takeIf { state.hasNr && radio.dualConnectivitySwitch }
        // The cell this app locked, while the radio still holds its channel (the radio keeps no PCI).
        fun pinned(rat: Rat, kind: String): CellLock? {
            val channel = kept.channels(rat)?.firstOrNull()
            if (channel == null) return null
            return remembered(sim, kind)?.takeIf { it.earfcn == channel } ?: CellLock(channel, -1)
        }
        if (way.mediatek == null && kept.pins.isEmpty()) forget(sim)
        fun technologies(available: Set<Rat>) = state.allowed?.let { mask -> available.filter { NetworkTypes.has(mask, it) }.toSet() } ?: available
        val via = "${lender.name} · ${way.kind.label}" + if (lender.asRoot()) " (root)" else ""
        // Remarks that go with every result: a path that leaves this SIM to Android's radio, and locks from before the
        // last boot that the radio can't confirm.
        val standing = listOfNotNull(
            way.remark?.let(context::say),
            context.getString(R.string.shizuku_restarted_unknown).takeIf { way.searches.uncertain(sim) },
        )
        fun note(vararg more: String?) = (standing + more.toList() + state.heldBack?.let(context::say)).filterNotNull().joinToString(" ").ifEmpty { null }
        val strayChannel = way.searches.strayChannel(kept, seen)?.let { context.getString(R.string.shizuku_stray_channel, it) }

        return when (way.kind) {
            Kind.ANDROID -> {
                val known = known(state, kept)
                val hardware = known.entries.associate { (rat, every) -> familyOf(rat) to every.toSet() }
                val nrModeSettable = state.hasNr && samsungNr.available
                val gsm1800 = way.searches.gsm1800(sim, kept)
                // GSM and 3G channels, whole ones: null where the radio doesn't hold them.
                fun older(rat: Rat): List<CellLock>? =
                    if (rat !in known || !radio.searchable || kept.channels(rat) == null && !way.searches.locksOlder(rat)) null else kept.channels(rat).orEmpty().map { CellLock(it, -1) }
                Forcing(
                    technologies = technologies(known.keys),
                    bands = known.entries.associate { (rat, every) -> familyOf(rat) to (kept.bands(rat) ?: every).toSet() },
                    nrMode = samsungNr.read(sim, SubscriptionManager.getDefaultDataSubscriptionId()) ?: NrMode.BOTH,
                    hardware = hardware,
                    lteCells = listOfNotNull(pinned(Rat.LTE, LTE)),
                    nrCell = null,
                    nrSeparate = false,
                    maxCells = 1,
                    pciOptional = true,
                    nrModeForced = if (nrModeSettable) null else false,
                    nrCells = if (Rat.NR in known) listOfNotNull(pinned(Rat.NR, NR)) else null,
                    gsmCells = older(Rat.GSM),
                    wcdmaCells = older(Rat.WCDMA),
                    older = SearchForcing.OLDER_RULES,
                    nrLockSa = false,
                    plmn = plmn,
                    nrModeSettable = nrModeSettable,
                    pciLock = false,
                    channelAsBand = way.phone.qualcomm,
                    via = via,
                    enDc = enDc,
                    usage = usages?.read(sim.subId),
                    // The radio HAL accepts any standard band; bands seen on this phone in this region come first.
                    seen = hardware.keys.associateWith { seenBands.here(it) },
                    note = note(way.searches.strayBand(kept, seen)?.let { context.getString(R.string.shizuku_stray_band, it) }, strayChannel),
                    androidBandMenu = way.phone.qualcomm && bandMenu,
                    legacyBandsNote = when {
                        way.phone.qualcomm && way.searches.oldQualcomm(sim) -> if (bandMenu) R.string.shizuku_legacy_bands_note else R.string.shizuku_legacy_bands_plain
                        gsm1800 == SearchForcing.Gsm1800.AT_RISK -> R.string.shizuku_gsm_1800_at_risk
                        gsm1800 == SearchForcing.Gsm1800.OFF -> R.string.shizuku_gsm_1800_off
                        gsm1800 == SearchForcing.Gsm1800.STAYS_OFF -> R.string.shizuku_gsm_1800_stays_off
                        else -> null
                    }?.let(context::getString),
                    off = if (gsm1800 == SearchForcing.Gsm1800.OFF || gsm1800 == SearchForcing.Gsm1800.STAYS_OFF) mapOf(BandFamily.GSM to setOf(1800)) else emptyMap(),
                )
            }
            Kind.MEDIATEK -> {
                val mediatek = way.mediatek!!
                val modem = mediatek.modem(sim.slot).read()
                val on = registered(sim)
                mediatek.learn(sim, on, modem.hardware, modem.bands)
                // Bands the network disables itself are hidden, as they would look like a lock.
                val hardware = modem.hardware.mapValues { (family, has) -> (has - mediatek.keptOff(sim, on, family)).ifEmpty { has } }
                val own = mediatek.cells(sim.slot)
                val throughRadio = own == null
                val (lte, nr) = own ?: (listOfNotNull(pinned(Rat.LTE, LTE)) to listOfNotNull(pinned(Rat.NR, NR)))
                val available = modem.copy(hardware = hardware).available
                modem.copy(
                    // Android's view when it holds part of the choice back; else the modem's.
                    technologies = if (state.heldBack != null) technologies(available) else modem.technologies,
                    hardware = hardware,
                    lteCells = lte,
                    nrCells = if (Rat.NR in available) nr else null,
                    // GSM and 3G cells can only be locked by the modem's own lock.
                    gsmCells = modem.gsmCells.takeUnless { throughRadio },
                    wcdmaCells = modem.wcdmaCells.takeUnless { throughRadio },
                    nrLockSa = false,
                    plmn = plmn,
                    nrModeSettable = false,
                    pciLock = !throughRadio,
                    via = via,
                    enDc = enDc,
                    // The modem lock's note (may release in a connection), or Android's stray channel (maybe a band's).
                    note = note(modem.note.takeUnless { throughRadio }, strayChannel.takeIf { throughRadio }),
                )
            }
            Kind.UNISOC -> {
                val modem = unisoc(way, sim).read(withNr = state.hasNr)
                modem.nrProblem?.let { log("Unisoc NR bands were not read: $it") }
                val hardware = unisocHardware(way, modem)
                val nrHas = hardware[BandFamily.NR].orEmpty()
                Forcing(
                    technologies = technologies(setOfNotNull(Rat.LTE, Rat.NR.takeIf { nrHas.isNotEmpty() })),
                    bands = hardware.mapValues { (family, has) -> (if (family == BandFamily.LTE) modem.lte else modem.nr.orEmpty()).toSet().ifEmpty { has } },
                    nrMode = NrMode.BOTH,
                    hardware = hardware,
                    lteCells = listOfNotNull(pinned(Rat.LTE, LTE)),
                    nrCell = null,
                    nrSeparate = false,
                    maxCells = 1,
                    pciOptional = true,
                    nrModeForced = false,
                    nrCells = if (nrHas.isNotEmpty()) listOfNotNull(pinned(Rat.NR, NR)) else null,
                    nrLockSa = false,
                    plmn = plmn,
                    nrModeSettable = false,
                    pciLock = false,
                    via = via,
                    enDc = enDc,
                    note = note(strayChannel),
                )
            }
        }
    }

    // ── Changing ──

    private suspend fun apply(way: Way, sim: Sim, command: ForcingCommand): List<Remark> {
        val state = types.read(sim)
        val searches = way.searches
        val known = known(state, searches.kept(sim))
        way.phone.fewNrBands = fewNr(sim)
        way.phone.ownWcdmaBands = ownWcdma(sim)

        suspend fun technologies(rats: Set<Rat>): List<Remark> {
            val mediatek = way.mediatek ?: return types.set(sim, rats)
            return try {
                // Android first, then the modem command: MediaTek's radio skips a setting it thinks is already applied,
                // and doesn't see one set by the command.
                types.set(sim, rats).also { runCatching { mediatek.technologies(sim.slot, rats - state.missing) } }
            } catch (refusal: Refusal) {
                try {
                    mediatek.technologies(sim.slot, rats - state.missing)
                } catch (failure: Exception) {
                    throw refusal
                }
                listOf(Remark(R.string.shizuku_types_by_at))
            }
        }

        suspend fun lockCell(rat: Rat, channel: Int, pcis: List<Int>): List<Remark> {
            val band = (if (rat == Rat.LTE) lteBandForEarfcn(channel) else nrBandForArfcn(channel.toLong(), seenBands.here(BandFamily.NR)))
                ?: throw Refusal(Remark(R.string.shizuku_channel_no_band, channel))
            val notes = way.mediatek?.lockCell(sim, rat, channel, pcis, band, known) ?: searches.lockChannel(sim, rat, channel, band, pcis.isNotEmpty(), known)
            remember(sim, if (rat == Rat.LTE) LTE else NR, CellLock(channel, pcis.firstOrNull() ?: -1))
            return notes
        }

        return when (command) {
            is ForcingCommand.Technologies -> technologies(command.technologies).also {
                // Samsung's radio drops its locks once the RATs change, so they are sent again.
                if (way.kind == Kind.ANDROID && Build.MANUFACTURER.equals("samsung", ignoreCase = true)) runCatching { searches.again(sim, known) }
            }
            is ForcingCommand.Bands -> {
                val family = if (command.family == BandFamily.NR_SA || command.family == BandFamily.NR_NSA) BandFamily.NR else command.family
                when (way.kind) {
                    Kind.ANDROID -> {
                        val rat = ratOf(family)
                        val every = known[rat] ?: throw Refusal(Remark(R.string.shizuku_no_such_bands, family.title))
                        if (command.bands.isEmpty() || command.bands.containsAll(every)) searches.freeBands(sim, rat, known) else searches.lockBands(sim, rat, command.bands.sorted(), known)
                    }
                    Kind.MEDIATEK -> {
                        val mediatek = way.mediatek!!
                        val on = registered(sim)
                        val offered = mediatek.modem(sim.slot).hardwareBands()[family].orEmpty().let { has -> (has - mediatek.keptOff(sim, on, family)).ifEmpty { has } }
                        mediatek.bands(sim, on, family, command.bands.takeUnless { it.isEmpty() || it.containsAll(offered) })
                    }
                    Kind.UNISOC -> {
                        val offered = unisocHardware(way, unisoc(way, sim).read(withNr = state.hasNr))[family].orEmpty()
                        unisocBands(way, sim, family, command.bands.takeUnless { it.isEmpty() || it.containsAll(offered) }, state.hasNr)
                    }
                }
            }
            is ForcingCommand.Mode -> {
                if (way.kind != Kind.ANDROID) throw Refusal(Remark(R.string.shizuku_samsung_no_mode))
                samsungNr.set(sim, SubscriptionManager.getDefaultDataSubscriptionId(), command.mode)
                emptyList()
            }
            is ForcingCommand.LockCells -> lockCell(Rat.LTE, command.earfcn, command.pcis)
            is ForcingCommand.LockNrCell -> lockCell(Rat.NR, command.arfcn, listOfNotNull(command.pci))
            // The radio HAL keeps one request for LTE and NR together, so both locks go.
            ForcingCommand.ReleaseCells, ForcingCommand.ReleaseNrCell -> (way.mediatek?.releaseCells(sim, known) ?: searches.freeChannels(sim, known, setOf(Rat.LTE, Rat.NR))).also { forget(sim) }
            is ForcingCommand.ReleaseCellOf -> way.mediatek?.releaseCells(sim, known)?.also { forget(sim) } ?: searches.freeChannels(sim, known, setOf(command.rat))
            is ForcingCommand.LockPlmn -> {
                val plmn = "%03d".format(command.mcc) + command.mnc.toString().padStart(command.mncDigits, '0')
                // Android answers once the modem registers or gives up: minutes at worst.
                if (!radio.chooseNetwork(sim.subId, plmn)) throw Refusal(Remark(R.string.shizuku_plmn_not_registered, PlmnLock(true, command.mcc, command.mnc, command.mncDigits).toString()))
                emptyList()
            }
            ForcingCommand.ReleasePlmn -> emptyList<Remark>().also { radio.chooseAutomatically(sim.subId) }
            is ForcingCommand.Usage -> emptyList<Remark>().also { setUsage(sim, command.usage) }
            // Modem commands only; Android has no equivalent.
            is ForcingCommand.LockCellOf -> when (way.kind) {
                Kind.MEDIATEK -> way.mediatek!!.lockOlderCell(sim, command)
                Kind.ANDROID -> searches.lockOlder(sim, command.rat, command.channels, command.pcs1900, known)
                Kind.UNISOC -> throw Refusal(Remark(R.string.shizuku_modem_only))
            }
            is ForcingCommand.BlockGsm, is ForcingCommand.BlockLte -> throw Refusal(Remark(R.string.shizuku_modem_only))
            is ForcingCommand.Choice -> throw Refusal(Remark(R.string.shizuku_modem_only))
            is ForcingCommand.Aggregation -> way.mediatek?.aggregation(sim, command.on) ?: throw Refusal(Remark(R.string.shizuku_modem_only))
            is ForcingCommand.ClearAll -> {
                if (radio.chosenNetwork(sim.subId) != null) runCatching { radio.chooseAutomatically(sim.subId) }
                // Each part separately, so one the radio refuses doesn't stop the others from resetting. The first
                // refusal is reported.
                val notes = ArrayList<Remark>()
                var refused: Exception? = null
                suspend fun part(work: suspend () -> Unit) {
                    try {
                        work()
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        if (refused == null) refused = failure else log("SIM ${sim.number}, Clear all, also: ${context.say(failure)}")
                    }
                }
                part {
                    notes += when (way.kind) {
                        Kind.ANDROID -> searches.freeAll(sim, known)
                        Kind.MEDIATEK -> way.mediatek!!.clear(sim, registered(sim), known)
                        Kind.UNISOC -> unisocClear(way, sim, state.hasNr, known)
                    }
                    forget(sim)
                }
                // RATs narrowed here reset to all the phone has; Samsung's NR mode to both SA and NSA.
                if (command.state.technologiesForced) part { notes += technologies(Rat.entries.toSet()) }
                if (command.state.modeForced && command.state.nrModeSettable) part { samsungNr.set(sim, SubscriptionManager.getDefaultDataSubscriptionId(), NrMode.BOTH) }
                if (command.state.usageForced) part { command.state.usageBefore?.let { setUsage(sim, it) } }
                refused?.let { throw it }
                notes
            }
        }
    }

    private fun setUsage(sim: Sim, wanted: UsageSetting) {
        if (usages == null || !radio.setUsage(sim.subId, AndroidUsage.number(wanted)) || !usages.settled(sim.subId, wanted)) throw Refusal(Remark(R.string.shizuku_usage_refused))
    }

    // ── Unisoc ──

    private fun unisoc(way: Way, sim: Sim) = UnisocBands { line -> way.at!!.send(sim.slot, line) }

    private fun unisocOpenKey(way: Way) = "unisocOpenLte.${way.phone.model}"

    /**
     * LTE bands the modem reported while nothing was locked, once seen: some modems then list every band instead of
     * "none", and only this list tells that apart from a lock.
     */
    private fun unisocOpen(way: Way): List<Int>? = memory[unisocOpenKey(way)]?.split(',')?.mapNotNull { it.toIntOrNull() }

    /**
     * Bands offered for a Unisoc modem, only as the phone tells them: LTE from the modem's FDD list, the bands it
     * reported open, those now on and those this phone has been on, as far as its words name them; NR as it lists them.
     */
    private fun unisocHardware(way: Way, modem: UnisocBands.State): Map<BandFamily, Set<Int>> = buildMap {
        unisocLte(unisocOpen(way).orEmpty(), modem.lteHas.orEmpty(), modem.lte, seenBands.here(BandFamily.LTE), modem.lteNameable)
            .takeIf { it.isNotEmpty() }?.let { put(BandFamily.LTE, it) }
        (modem.nrHas.orEmpty() + modem.nr.orEmpty()).toSet().takeIf { it.isNotEmpty() }?.let { put(BandFamily.NR, it) }
    }

    /** Locks a family to [bands], or opens it (null); the modem applies it after a radio restart. */
    private suspend fun unisocBands(way: Way, sim: Sim, family: BandFamily, bands: Set<Int>?, hasNr: Boolean): List<Remark> {
        val modem = unisoc(way, sim)
        val list = bands?.sorted().orEmpty()
        if (family == BandFamily.LTE) modem.hold(lte = list, nr = null) else modem.hold(lte = null, nr = list)
        restart.airplane()
        val now = modem.read(withNr = hasNr)
        val on = if (family == BandFamily.LTE) now.lte else now.nr.orEmpty()
        when {
            bands != null -> if (on.isEmpty() || !bands.containsAll(on)) throw Refusal(Remark(R.string.shizuku_unisoc_kept))
            family == BandFamily.LTE && on.isNotEmpty() -> memory[unisocOpenKey(way)] = on.joinToString(",")
        }
        return listOf(Remark(R.string.shizuku_radio_restarted))
    }

    private suspend fun unisocClear(way: Way, sim: Sim, hasNr: Boolean, known: Map<Rat, List<Int>>): List<Remark> {
        val modem = unisoc(way, sim)
        val before = modem.read(withNr = hasNr)
        modem.hold(lte = emptyList(), nr = emptyList<Int>().takeIf { !before.nrHas.isNullOrEmpty() })
        val notes = if (way.searches.kept(sim).all.isNotEmpty()) way.searches.freeAll(sim, known) else emptyList<Remark>().also { way.searches.letGo(sim) }
        restart.airplane()
        modem.read(withNr = false).lte.takeIf { it.isNotEmpty() }?.let { memory[unisocOpenKey(way)] = it.joinToString(",") }
        return notes + Remark(R.string.shizuku_radio_restarted)
    }

    // ── Other controls ──

    /** Turns EN-DC (NSA) on or off for the SIM (slot from 0). */
    suspend fun setEnDc(slot: Int, enabled: Boolean): Outcome = owned {
        val way = way?.takeIf { ready() && !mediatekRil } ?: return@owned Outcome(null, statusLine(), null)
        val sim = simOf(slot)
        withContext(Dispatchers.IO) {
            val error = try {
                when (val code = radio.setDualConnectivity(sim.subId, enabled)) {
                    0 -> null
                    1 -> context.getString(R.string.shizuku_endc_not_now)
                    2 -> context.getString(R.string.shizuku_endc_error)
                    3 -> context.getString(R.string.shizuku_endc_refused)
                    else -> context.getString(R.string.shizuku_endc_code, code)
                }
            } catch (failure: Exception) {
                context.say(failure)
            }
            Outcome(runCatching { read(way, sim) }.getOrNull(), error, null)
        }
    }

    /** Restarts the modem (telephony's modem reboot, else the SIM's radio off and on); null when done, else why not. */
    suspend fun restartModem(slot: Int): String? = owned {
        if (mediatekRil) return@owned "MediaTek: the modem restart is not available yet"
        if (!ready()) connectLocked()?.let { return@owned it }
        val sim = simOf(slot)
        withContext(Dispatchers.IO) {
            try {
                restart.modem(sim)?.let { log("SIM ${sim.number}: " + context.say(it)) }
                null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                context.say(failure)
            }
        }
    }

    /** Opens Samsung's band menu (*#2263#): through Shizuku where it runs, else through Samsung's telecom only. */
    suspend fun openSamsungMenu(): String? = try {
        SamsungBandMenu.open(context, shizuku = ShizukuAccess.allowed())
        null
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        context.say(failure)
    }

    /** Opens Android's band mode page ([PhoneBandMenu]); returns what went wrong, if anything. */
    suspend fun openBandMenu(): String? = try {
        PhoneBandMenu.open(context, shizuku = ShizukuAccess.allowed())
        null
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        context.say(failure)
    }

    /** Phone state as seen by this path, plus the attempt journal, for the debug archive. */
    fun diagnostics(): String = buildString {
        appendLine(lender.summary(context))
        appendLine("Status: ${statusState.value}")
        if (mediatekRil) appendLine("MediaTek OEM request: ${ShellCalls.mtkAtAvailable}, by slot: ${ShellCalls.mtkBySlot}")
        val way = way
        if (way != null && lender.allowed()) runCatching {
            appendLine("Modem: ${way.chip}; held through ${way.kind.label}" + (way.at?.name?.let { " ($it)" } ?: ""))
            appendLine("System selection: ${radio.searchable}, EN-DC switch: ${radio.dualConnectivitySwitch}, Samsung NR mode: ${samsungNr.available}")
            samsungNr.calls().takeIf { it.isNotEmpty() }?.let { appendLine("One UI telephony: $it") }
            appendLine("Radio: ${way.searches.learnt()}")
            way.at?.let { appendLine("AT through telephony names the SIM: ${it.namesSim}") }
            for (slot in 0..1) {
                val sim = simOf(slot).takeIf { it.subId >= 0 } ?: continue
                appendLine("SIM ${sim.number} (subscription ${sim.subId}): types ${types.read(sim).masks}; kept ${way.searches.kept(sim)}; reported ${runCatching { radio.searches(sim.subId) }.getOrElse { it.message }}")
            }
            // The MediaTek modem's own lock state; only queries are sent here.
            val at = way.at
            if (way.kind == Kind.MEDIATEK && at != null) {
                val main = com.efira.app.modem.mtk.MediatekSource.mainSlot()
                for (slot in 0..1) {
                    if (simOf(slot).subId < 0 || (!at.namesSim && slot != main)) continue
                    val answers = MEDIATEK_QUESTIONS.joinToString("; ") { question ->
                        "$question → " + runCatching { at.send(slot, question).lines().joinToString(" ") }.getOrElse { "(${it.message})" }
                    }
                    appendLine("MediaTek, SIM ${slot + 1}: $answers")
                }
            }
        }.onFailure { appendLine("(not read: ${it.message})") }
        synchronized(journal) { journal.forEach(::appendLine) }
    }

    // Cells this app locked, per SIM: the radio HAL keeps only the channel, not the PCI, so the request is stored here.
    private fun remember(sim: Sim, kind: String, cell: CellLock) {
        prefs.edit().remove("$NR.sim${sim.number}").remove("$LTE.sim${sim.number}").putString("$kind.sim${sim.number}", "${cell.earfcn},${cell.pci}").apply()
    }

    private fun forget(sim: Sim) {
        if (prefs.contains("$LTE.sim${sim.number}") || prefs.contains("$NR.sim${sim.number}")) prefs.edit().remove("$LTE.sim${sim.number}").remove("$NR.sim${sim.number}").apply()
    }

    private fun remembered(sim: Sim, kind: String): CellLock? = prefs.getString("$kind.sim${sim.number}", null)?.split(',')?.let { parts ->
        val channel = parts.getOrNull(0)?.toIntOrNull() ?: return@let null
        CellLock(channel, parts.getOrNull(1)?.toIntOrNull() ?: -1)
    }

    private fun familyOf(rat: Rat): BandFamily = when (rat) {
        Rat.LTE -> BandFamily.LTE
        Rat.NR -> BandFamily.NR
        Rat.WCDMA -> BandFamily.WCDMA
        Rat.GSM -> BandFamily.GSM
        Rat.CDMA, Rat.EVDO -> BandFamily.CDMA
    }

    private fun ratOf(family: BandFamily): Rat = when (family) {
        BandFamily.LTE -> Rat.LTE
        BandFamily.NR, BandFamily.NR_SA, BandFamily.NR_NSA -> Rat.NR
        BandFamily.WCDMA -> Rat.WCDMA
        BandFamily.GSM -> Rat.GSM
        BandFamily.CDMA -> Rat.CDMA
    }

    internal companion object {
        /** MediaTek queries for the debug archive: bands, RATs, cell lock (and its syntax), CA. */
        private val MEDIATEK_QUESTIONS = listOf("AT+EPBSEH?", "AT+EPBSE?", "AT+ERAT?", "AT+EMMCHLCK?", "AT+EMMCHLCK=?", "AT+ECASW?")

        private const val LTE = "lte"
        private const val NR = "nr"

        /** Preferences file older versions kept the locks in. */
        private const val EARLIER_PREFS = "efira_forcing"
        /** One line per lock step (at most 28 per lock): enough for an evening of tries. */
        private const val JOURNAL_LINES = 300

        /** Reads slower than this, and queue waits longer than [WAIT_WORTH_SAYING_MS], get a log line. */
        private const val SLOW_READ_MS = 3_000L
        private const val WAIT_WORTH_SAYING_MS = 500L

        /** Backend name for MediaTek before Android 11. */
        private const val MEDIATEK_RIL = "MediaTek AT (RIL)"

        private const val QUALCOMM = "Qualcomm"
        private const val MEDIATEK = "MediaTek"
        private const val UNISOC = "Unisoc"

        /** The first NR FR2 (mmWave) band. */
        private const val FR2_FIRST = 257

        /** LTE bands offered on a Unisoc modem: every list the phone gave, within the bands its words can name. */
        internal fun unisocLte(open: Collection<Int>, fdd: Collection<Int>, on: Collection<Int>, seen: Collection<Int>, nameable: Collection<Int>): Set<Int> =
            (open + fdd + on + seen).filter { it in nameable }.toSortedSet()

        /**
         * The modem vendor: Unisoc when [unisoc] (the one detector, UnisocSource.likely), else from the chip, board and
         * radio software strings ([hints], lowercase). A Tensor Pixel with a MediaTek modem names it only in its radio
         * software ("mtk-t900-release"), so MediaTek is checked before Google's and Samsung's own chips.
         */
        internal fun chipOf(hints: String, unisoc: Boolean): String = when {
            unisoc -> UNISOC
            listOf("qti", "qcom", "qualcomm").any { it in hints } -> QUALCOMM
            "mediatek" in hints || Regex("""\bmt\d{4}|\bmtk""").containsMatchIn(hints) -> MEDIATEK
            "google" in hints || Regex("""gs\d{3}|zuma|laguna|malibu""").containsMatchIn(hints) -> "Tensor"
            "samsung" in hints || "exynos" in hints || Regex("""s5e\d{4}|erd\d{4}""").containsMatchIn(hints) -> "Exynos"
            else -> "unknown"
        }

        /** Band numbers this Android's radio HAL names (AccessNetworkConstants); empty when they can't be read. */
        private fun named(kind: String): Set<Int> = runCatching {
            Class.forName("android.telephony.AccessNetworkConstants\$$kind").fields
                .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }.map { it.getInt(null) }.toSet()
        }.getOrDefault(emptySet())

        private fun nameable(every: List<Int>, kind: String): List<Int> = named(kind).let { named -> if (named.isEmpty()) every else every.filter { it in named } }

        private val EVERY_LTE: List<Int> by lazy { nameable(LTE_BANDS, "EutranBand") }
        private val EVERY_NR: List<Int> by lazy { nameable(NR_BANDS, "NgranBands") }

        /** UMTS bands by number (the HAL also has TD-SCDMA's lettered bands, numbered from 101). */
        private val EVERY_WCDMA: List<Int> by lazy { named("UtranBand").filter { it in 1..99 }.sorted().ifEmpty { (1..14) + 19 } }
        private val EVERY_GSM = listOf(850, 900, 1800, 1900)
    }
}
