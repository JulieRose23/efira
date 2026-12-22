package com.efira.app.modem.qc

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimSlots
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONObject
import java.io.IOException

/**
 * Reads a Qualcomm modem with root. Each second, one round of QMI requests per SIM goes through the QMI helper
 * (modemd/efira-qmid.c, a pipe to the modem's services: [QmiPipe]) and [QmiRound] turns the replies into cells. Beyond
 * what Android gives any app, this adds CA carriers with their PCI, neighbours on every measured channel, levels to
 * 0.1 dB and timing advance in idle. Reading never changes the modem; only [control] (technologies, bands, cell
 * locks) does.
 *
 * [readings] throws [RootFailure] when there is no root or the helper can't be reached (e.g. not a Qualcomm modem);
 * the monitor then falls back to Android telephony.
 */
class QualcommSource(
    private val context: Context,
    /**
     * Whether the DIAG helper also reads the phone's own modem in memory-device mode (off by default). An external
     * modem is always read that way, since its DCI logs don't name the SIM. The SoC's modem names it over DCI too
     * (Snapdragon 750G: same logs for both SIMs either way), so off lets other diagnostic apps read alongside. A helper
     * running with the other choice is restarted.
     */
    private val memoryDevice: () -> Boolean = { false },
    /**
     * How much raw DIAG goes into the modem log (off by default): 0 none, 1 the standard logs and events the app reads,
     * 2 everything the modem sends. [onDiag] receives it.
     */
    private val rawDiag: () -> Int = { 0 },
) {
    private val qmi = RootHelper(context, asset = "modem/efira-qmid", process = "efira-qmid", socketName = "efira_qmi", version = QMI_HELPER_VERSION)
    private val pipe = QmiPipe { line -> qmi.request(line) }
    private val nrLists = NrListsMemory(context)
    private val modem = QmiControl(pipe, journal = { sim, text -> com.efira.app.modem.ModemJournal.add(text, sim - 1) }, known = nrLists.get(), keep = nrLists::put)

    private fun simClient(sim: Int, sure: Boolean = false) = QmiControl.simClient(sim, sure)

    /** Versions of the QMI and DIAG helpers bundled with the app (recorded in modem logs). */
    val helperVersions: Map<String, String> get() = mapOf("qmi" to QMI_HELPER_VERSION, "diag" to DIAG_HELPER_VERSION)
    private val diag = RootHelper(
        context, asset = "modem/efira-diagd", process = "efira-diagd", socketName = "efira_diag", version = DIAG_HELPER_VERSION,
        arguments = { "-md " + diagMdMode() },
    )

    /** DIAG helper read mode (efira-diagd -md): memory-device for any modem, or for an external one only. */
    private fun diagMdMode() = if (memoryDevice()) "auto" else "external"

    /** Why DIAG isn't being read (QMI reading continues without it); null while it is. */
    @Volatile
    var diagProblem: String? = null
        private set
    private var diagRetryAt = 0L
    /** Next "stats" ping while the helper is up without DIAG logs (QRTR commands or userspace SIP capture). */
    private var diagStatsAt = 0L
    private var diagNoLogs = false
    private var diagSipCap = false

    /** From the DIAG helper's last report: idle time (null if unknown) and logs since start; plus what they mean. */
    private var diagQuiet: Long? = null
    private var diagLogs = 0L
    /** The helper found the modem missing from the kernel's DIAG driver (modemd/efira-diagd.c modem_probe). */
    private var diagAbsent = false
    private val diagWatch = DiagWatch()
    private val logsRetry = LogsRetry()

    /**
     * Raw logs the helper passed on since the last round (layer-3 messages and RACH logs), in the modem's order
     * (QcDecode.log names them).
     */
    @Volatile
    var onLogs: ((List<QcLogRaw>) -> Unit)? = null
    private var signallingSince = 0L
    private var combosSince = 0L

    /** Raw DIAG, every log and event as the modem sent it, while [rawDiag] asks for it. */
    @Volatile
    var onDiag: ((com.efira.app.modem.log.DiagRecord) -> Unit)? = null
    private val rawStream = RawStream(com.efira.app.modem.log.DiagRecord.QUALCOMM)

    /** Logs the kernel dropped before the helper at the last check (-1 unknown), and when combo logs last came. */
    private var droppedLogs = -1
    private var combosAt = 0L

    /** The helper's last status for memory-device mode, for the journal. */
    private var diagMd = "off"
    /** The state of the session on a 5G modem beside the chip's; null on a phone without one. */
    private var diagNrModem: String? = null

    /** Each SIM's network (MCC, MNC as the cell gives them) by slot in the last round; [nrCycle] bars NR on it. */
    @Volatile
    private var serving: Map<Int, Pair<String, String>> = emptyMap()

    /**
     * Each SIM's last network, kept through rounds without one (the radio briefly off after a setting change); the LTE
     * CA combinations filter is read and set for it.
     */
    private val lastServing = java.util.concurrent.ConcurrentHashMap<Int, Pair<String, String>>()

    /** Hardware bands by technology as the modem names them (read once); empty until read. */
    val hardwareBands: Map<String, List<Int>>
        get() = modem.hardware?.let { mapOf("gsm" to it.gsm.toList(), "wcdma" to it.wcdma.toList(), "lte" to it.lte.toList(), "nr" to it.nr.toList()) }.orEmpty()

    /** A reading every [intervalMs], re-evaluated each time since the setting may change. */
    fun readings(intervalMs: () -> Long = { 1_000 }): Flow<Reading> = flow {
        qmi.ensure()
        runCatching { modem.readHardware() }
        try {
            while (true) {
                val started = android.os.SystemClock.elapsedRealtime()
                emit(read())
                delay((intervalMs() - (android.os.SystemClock.elapsedRealtime() - started)).coerceAtLeast(MIN_GAP_MS))
            }
        } finally {
            qmi.close()
            // Left alone, the DIAG helper unsubscribes and exits within seconds.
            diag.close()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Forcing for a SIM (slot from 0): reads the modem's state, sends the requests [change] makes, and reads it again
     * ([QmiControl.control]). These are the only requests that change the modem. Blocking: call off the main thread.
     * Throws when the helper can't be reached.
     */
    fun control(slot: Int, change: ((QmiHeld) -> List<QmiRequest>)? = null): Pair<QmiHeld, String?> = synchronized(controlLock) {
        qmi.ensure()
        modem.control(slot + 1, change)
    }

    private val controlLock = Any()

    /**
     * Reads the modem's identity, the SIM's IMS and the SIM's files (slot from 0) via other services ([qmiRead]);
     * changes nothing. Blocking: call off the main thread. Throws when the helper can't be reached.
     */
    fun details(slot: Int): ModemDetails {
        qmi.ensure()
        val dms = qmiRead(ModemInfoReads.dms)
        val ims = qmiRead(ModemInfoReads.ims(slot))
        val card = qmiRead(ModemInfoReads.card(slot))
        val files = ModemInfoReads.simFiles + ModemInfoReads.fiveGsFiles
        val usim = qmiRead(ModemInfoReads.simFiles.map { ModemInfoReads.readUsim(slot, it) } + ModemInfoReads.fiveGsFiles.map { ModemInfoReads.readUsim(slot, it, listOf(ModemInfoReads.DF_5GS)) })
        val ecc = qmiRead(ModemInfoReads.readUsimRecords(slot, ModemInfoReads.EF_ECC, ModemInfoReads.ECC_RECORDS))
        val sim = SimFiles.of(card, files.zip(usim).toMap(), ecc)
        // Where the card conceals the identity itself, it is asked for a SUCI to learn the scheme it uses.
        val usimAid = sim?.apps?.firstOrNull { it.kind == "USIM" }?.aid
        val withSuci = if (sim?.suci == Suci.BY_SIM && usimAid != null) sim.copy(cardSuci = runCatching { cardSuci(slot, usimAid) }.getOrNull()) else sim
        return ModemDetails(
            dms = DmsInfo.of(ModemInfoReads.dms.zip(dms).mapNotNull { (entry, frame) -> frame?.let { entry.substring(3, 7).toInt(16) to it } }.toMap()),
            ims = ImsStatus.of(listOf(0x0033, 0x0020, 0x0021).zip(ims).mapNotNull { (message, frame) -> frame?.let { message to it } }.toMap()),
            sim = withSuci,
            at = System.currentTimeMillis(),
        )
    }

    /**
     * GET IDENTITY on a logical channel to the USIM ([SimFiles.cardSuci]), on a UIM client of its own: the channel's
     * number is known only from the opening reply, so the requests go one by one. The channel outlives the client that
     * opened it (X52), so it is closed by itself first.
     */
    private fun cardSuci(slot: Int, aid: String): SuciScheme? {
        fun ask(request: QmiRequest) = pipe.ask(ModemInfoReads.UIM, request, SUCI_CLIENT, waitMs = ONCE_WAIT_MS).done
        try {
            val opened = ask(ModemInfoReads.openChannel(slot, aid)) ?: ask(ModemInfoReads.openChannel(slot, aid, older = true)) ?: return null
            val channel = opened.value(0x10)?.firstOrNull()?.toInt()?.and(0xFF) ?: return null
            try {
                return SimFiles.cardSuci { cla, ins, p1, p2, p3 ->
                    val command = byteArrayOf(cla.toByte(), ins.toByte(), p1.toByte(), p2.toByte(), p3.toByte())
                    ask(ModemInfoReads.apdu(slot, channel, command))?.value(0x10)?.takeIf { it.size >= 2 }?.let { v ->
                        v.copyOfRange(2, minOf(v.size, 2 + ((v[0].toInt() and 0xFF) or ((v[1].toInt() and 0xFF) shl 8))))
                    }
                }
            } finally {
                runCatching { ask(ModemInfoReads.closeChannel(slot, channel)) }
            }
        } finally {
            runCatching { pipe.close(ModemInfoReads.UIM, SUCI_CLIENT) }
        }
    }

    /**
     * RF front end chips and transceiver ([RfFrontEnds]): asked from the modem, else from its bus scan file; plus the
     * modem's RF device report (RF start, chip roles, transceiver name, mmWave card), alone if neither gave a list.
     * Read-only, via the DIAG helper, once per app run since the hardware doesn't change. A modem that gave nothing
     * isn't asked again either: an unanswered command costs the helper 2 s each time. Null when neither gave a list.
     * A transceiver none of them names is looked up on every call ([gnssTransceiver]): its log comes only once GNSS has run.
     * Throws when the helper can't be reached (then retried next time). Blocking: call off the main thread.
     */
    fun rfFrontEnd(): RfFrontEnd? {
        if (!frontEndRead) readFrontEnd()
        val known = frontEnd ?: return null
        if (known.transceivers.isNotEmpty()) return known
        val name = runCatching { gnssTransceiver() }.getOrNull() ?: return known
        return RfFrontEnds.withGnss(known, name).also { frontEnd = it }
    }

    /**
     * The transceiver's name from the newest GNSS logs the DIAG helper kept ([RfFrontEnds.fromGnss]); remembered for
     * good once seen. Null until GNSS has run beside the helper, and on a modem whose log has no name.
     */
    private fun gnssTransceiver(): String? {
        val prefs = context.getSharedPreferences("rf_front_end", Context.MODE_PRIVATE)
        prefs.getString("transceiver", null)?.let { return it }
        diag.ensure()
        val logs = diag.request(JSONObject().put("cmd", "raw").put("code", "%04X".format(RfFrontEnds.GNSS_STATUS))).optJSONArray("logs") ?: return null
        val name = (logs.length() - 1 downTo 0).firstNotNullOfOrNull { index ->
            logs.optJSONObject(index)?.optString("hex")?.let { RfFrontEnds.fromGnss(hexToBytes(it)) }
        } ?: return null
        prefs.edit().putString("transceiver", name).apply()
        return name
    }

    private fun readFrontEnd() {
        diag.ensure()
        val asked = runCatching { RfFrontEnds.fromModem(diagPacket(RfFrontEnds.QUERY)) }.getOrNull()
        val list = asked?.takeIf { it.devices.isNotEmpty() }
            ?: runCatching { efsRead(RfFrontEnds.SCAN, FRONT_END_MAX)?.let(RfFrontEnds::fromScan) }.getOrNull()?.takeIf { it.devices.isNotEmpty() }
            ?: asked
        // The modem's report: RF start, each chip's role, the transceiver name, the mmWave card.
        val report = runCatching { efsRead(RfFrontEnds.REPORT, FRONT_END_MAX)?.toString(Charsets.ISO_8859_1)?.let(RfFrontEnds::report) }.getOrNull()
        frontEnd = RfFrontEnds.withReport(list, report)
        frontEndRead = true
    }

    @Volatile private var frontEnd: RfFrontEnd? = null

    /**
     * The modem's capability settings files, decoded ([EfsMisc]): every one present, plus the Release 11 capabilities
     * its software has by default (asked over DIAG). Read-only, via the DIAG helper. Blocking.
     */
    fun efsDecoded(): List<EfsMisc.Item> {
        diag.ensure()
        fun read(path: String): ByteArray? = runCatching { efsRead(path, EfsMisc.MAX) }.getOrNull()
        fun swDefault(tdd: Boolean): ByteArray? = runCatching { EfsMisc.swDefault(diagPacket(EfsMisc.swDefaultQuery(tdd))) }.getOrNull()
        return EfsMisc.decode(::read, swDefault(false), swDefault(true))
    }
    @Volatile private var frontEndRead = false

    /** SAR state set by the phone (QMI SAR GET_STATE, read-only); null if the modem doesn't answer. */
    fun sarState(): QmiReply? = runCatching {
        qmi.ensure()
        qmiRead(listOf("11:0002")).firstOrNull()
    }.getOrNull()

    /**
     * Reads from other services, each written "SS:MMMM" or "SS:MMMM:<values in hex>" (service, message). Returns the
     * replies in order, null where one didn't come back whole. Each service gets a client for these reads only, with
     * requests in order (the first binds it to a SIM where the service needs that).
     */
    private fun qmiRead(entries: List<String>): List<QmiReply?> {
        val asked = entries.map { entry ->
            val parts = entry.split(':')
            parts[0].toInt(16) to QmiRequest(parts[1].toInt(16), parts.getOrNull(2)?.let(::hexToBytes) ?: ByteArray(0))
        }
        val answers = arrayOfNulls<QmiReply>(entries.size)
        for ((service, indexes) in asked.indices.groupBy { asked[it].first }) {
            val got = pipe.ask(service, indexes.map { asked[it].second }, waitMs = ONCE_WAIT_MS, close = true)
            indexes.forEachIndexed { at, index -> answers[index] = got[at].reply }
        }
        return answers.toList()
    }

    /**
     * Whether the modem holds the license some newer modems need to write unencrypted logs; null if it lacks the
     * command or doesn't say. Read-only, via the DIAG helper. Blocking.
     */
    fun diagLicense(): Boolean? {
        diag.ensure()
        val reply = diag.request(JSONObject().put("cmd", "diag_license"))
        return if (reply.optBoolean("ok")) licenseHeld(reply.optInt("status", -1)) else null
    }

    /**
     * The latest raw payload of every non-signalling log the DIAG helper listens to, as the helper's JSON, for the
     * debug archive (which log versions this modem writes and what they look like). Null if the helper can't be asked.
     */
    fun diagRaws(): String? = try {
        diag.ensure()
        diag.requestLine(JSONObject().put("cmd", "raws"))
    } catch (_: Exception) {
        null
    }

    /** Lists a modem file system (EFS) directory via the DIAG helper. Throws with the modem's errno on failure. */
    fun efsListing(path: String): EfsListing {
        val reply = efsAsk(JSONObject().put("cmd", "efs_ls").put("path", path))
        val entries = reply.optJSONArray("entries")
        val list = (0 until (entries?.length() ?: 0)).mapNotNull { index ->
            val item = entries!!.optJSONObject(index) ?: return@mapNotNull null
            EfsEntry(item.optString("n"), item.optInt("t"), item.optInt("s"), item.optInt("m"), item.optLong("d"), item.optString("l").ifEmpty { null })
        }
        return EfsListing(list.sortedWith(compareBy({ !it.directory }, { it.name.lowercase() })), reply.optBoolean("cut"))
    }

    fun efsList(path: String): List<EfsEntry> = efsListing(path).entries

    /** What the modem reports for a path; null if nothing is there. */
    fun efsStat(path: String): EfsStat? {
        diag.ensure()
        val reply = diag.request(JSONObject().put("cmd", "efs_stat").put("path", path))
        if (!reply.optBoolean("ok")) {
            if (reply.optInt("errno") == 2) return null
            throw EfsFailure(reply.optString("error", "refused"), reply.optInt("errno"))
        }
        return EfsStat(reply.optInt("mode"), reply.optInt("size", -1), reply.optLong("mtime"), reply.optString("link").ifEmpty { null })
    }

    /**
     * Writes a modem file system file via the DIAG helper: an NV item file by default, a regular one with [item] false.
     * Only small files under /nv/item_files/, except the editor's [wide] writes, which go anywhere and write regular
     * files of any length in pieces. Throws with the modem's errno when refused.
     */
    fun efsWrite(path: String, content: ByteArray, item: Boolean = true, wide: Boolean = false) {
        var at = 0
        do {
            val piece = if (wide && !item) minOf(content.size - at, WRITE_PIECE) else content.size
            val body = JSONObject().put("cmd", "efs_write").put("path", path).put("hex", hexOf(content, at, piece))
            if (!item) body.put("kind", "file")
            if (wide) body.put("wide", true)
            if (at > 0) body.put("at", at)
            efsAsk(body)
            at += piece
        } while (at < content.size)
    }

    /** Removes an NV item file (back to default); no-op if absent. [wide]: any file, or an empty [directory]. */
    fun efsDelete(path: String, wide: Boolean = false, directory: Boolean = false) {
        val body = JSONObject().put("cmd", "efs_delete").put("path", path)
        if (wide) body.put("wide", true)
        if (directory) body.put("dir", true)
        efsAsk(body)
    }

    /** Creates a directory and its parents; an existing one is not an error (for the editor). */
    fun efsMkdir(path: String) {
        efsAsk(JSONObject().put("cmd", "efs_mkdir").put("path", path).put("wide", true))
    }

    /** Sets the permission bits ([mode], 0..07777) of a file or directory (for the editor). */
    fun efsChmod(path: String, mode: Int) {
        efsAsk(JSONObject().put("cmd", "efs_chmod").put("path", path).put("mode", mode and EfsEntry.PERMISSIONS).put("wide", true))
    }

    /** Size and free space of the modem file system; null if the helper can't parse the modem's numbers. */
    fun efsSpace(): EfsSpace? {
        val reply = efsAsk(JSONObject().put("cmd", "efs_space"))
        val block = reply.optLong("block")
        if (block <= 0 || !reply.has("blocks") || !reply.has("avail")) return null
        return EfsSpace(block * reply.optLong("blocks"), block * reply.optLong("avail"))
    }

    /** A file system request that answers "ok" or throws with the modem's errno. */
    private fun efsAsk(body: JSONObject): JSONObject {
        diag.ensure()
        val reply = diag.request(body)
        if (!reply.optBoolean("ok")) throw EfsFailure(reply.optString("error", "refused"), reply.optInt("errno"))
        return reply
    }

    /** Whether [path] is an NV item file (EFS type 15), from its directory listing. */
    fun efsIsItem(path: String): Boolean = efsList(path.substringBeforeLast('/').ifEmpty { "/" }).firstOrNull { it.name == path.substringAfterLast('/') }?.item ?: true

    /** Syncs and refreshes EFS after a write (RadioControl). The flash sync continues for a while ([EfsSync]). */
    fun efsCommit(): EfsSync {
        diag.ensure()
        val reply = diag.request(JSONObject().put("cmd", "efs_commit"))
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "commit refused"))
        return EfsSync(reply.optBoolean("synced"), if (reply.has("sync")) reply.optLong("sync") else null)
    }

    /** Whether the sync [efsCommit] started has reached flash; null when the modem doesn't answer that. */
    fun efsSynced(token: Long): Boolean? {
        diag.ensure()
        val reply = diag.request(JSONObject().put("cmd", "efs_synced").put("sync", token))
        return if (reply.optBoolean("ok")) reply.optBoolean("synced") else null
    }

    /** A SIM's numbered NV item (slot from 0) as the modem returns it; throws when the modem rejects the command. */
    fun nvItemRead(item: Int, slot: Int): NvItem {
        val reply = diagAsk(JSONObject().put("cmd", "nv_read").put("item", item).put("sim", slot))
        return NvItem(reply.optInt("status"), hexToBytes(reply.optString("hex")))
    }

    /** Writes a numbered NV item (at most 128 bytes, zero-padded); returns the modem's status, 0 on success. */
    fun nvItemWrite(item: Int, slot: Int, content: ByteArray): Int =
        diagAsk(JSONObject().put("cmd", "nv_write").put("item", item).put("sim", slot).put("hex", hexOf(content, 0, content.size))).optInt("status")

    /** Sends the service programming code (six digits); true if accepted and NV items are unlocked for writing. */
    fun serviceCode(code: String): Boolean = diagAsk(JSONObject().put("cmd", "spc").put("code", code)).optBoolean("unlocked")

    fun diagPacket(packet: ByteArray): ByteArray = hexToBytes(diagAsk(JSONObject().put("cmd", "packet").put("hex", hexOf(packet, 0, packet.size))).optString("hex"))

    /** A command the modem may reject: throws [DiagRefusal] with the reply's first byte, [IOException] if none came. */
    private fun diagAsk(body: JSONObject): JSONObject {
        diag.ensure()
        val reply = diag.request(body)
        if (reply.optBoolean("ok")) return reply
        if (reply.has("code")) throw DiagRefusal(reply.optInt("code"))
        throw IOException(reply.optString("error", "refused"))
    }

    private fun hexOf(bytes: ByteArray, from: Int, count: Int): String {
        val out = StringBuilder(count * 2)
        for (index in from until from + count) {
            val value = bytes[index].toInt() and 0xFF
            out.append(HEX[value ushr 4]).append(HEX[value and 15])
        }
        return out.toString()
    }

    /** Puts the modem into low power (radio off) or back online via DIAG, around a settings change. */
    fun modemMode(lowPower: Boolean) {
        diag.ensure()
        val reply = diag.request(JSONObject().put("cmd", "modem_mode").put("mode", if (lowPower) "lpm" else "online"))
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "mode refused"))
    }

    /**
     * Runs [work] with the radio off, then puts it back on, always. The modem forgets the networks its SIMs are held to
     * as it enters low power ([PlmnLockMemory]), and again as it leaves it: those the app set are put back right after,
     * before the SIM is registered elsewhere. Null on success, else the error.
     */
    private fun inLowPower(work: () -> Unit): String? {
        val networks = (0..1).mapNotNull { slot -> plmnLocks.get(slot)?.takeIf { plmnHeld(slot, it) == PlmnKeeper.Held.KEPT }?.let { slot to it } }
        var error: String? = null
        try {
            enterLowPower()
            work()
        } catch (failure: Exception) {
            error = failure.message ?: failure.javaClass.simpleName
        } finally {
            runCatching { modemMode(lowPower = false) }.onFailure { error = error ?: (it.message ?: "online failed") }
        }
        for ((slot, lock) in networks) putPlmnBack(slot, lock)
        return error
    }

    /** Holds the SIM in [slot] to [lock] again; when the modem does not take it, [keepPlmnLocks] tries later. */
    private fun putPlmnBack(slot: Int, lock: com.efira.app.modem.PlmnLock) {
        val request = QmiForcing.network(com.efira.app.modem.ForcingCommand.LockPlmn(lock.mcc, lock.mnc, lock.mncDigits))
        var failure: String? = null
        for (attempt in 1..PLMN_TRIES) {
            failure = runCatching {
                QmiForcing.failure(pipe.ask(QmiService.NAS, request, simClient(slot + 1, sure = true), write = true, waitMs = ONCE_WAIT_MS))
            }.getOrElse { it.message ?: it.javaClass.simpleName }
            Thread.sleep(PLMN_TRY_MS)
            if (failure == null && plmnHeld(slot, lock) == PlmnKeeper.Held.KEPT) return
        }
        com.efira.app.modem.ModemJournal.add("PLMN lock $lock not put back after the radio was off" + (failure?.let { ": $it" } ?: ""), slot)
    }

    private fun plmnHeld(slot: Int, lock: com.efira.app.modem.PlmnLock): PlmnKeeper.Held = runCatching {
        pipe.ask(QmiService.NAS, QmiSelection.REQUEST, simClient(slot + 1), waitMs = ONCE_WAIT_MS).reply?.let { PlmnKeeper.held(lock, it) }
    }.getOrNull() ?: PlmnKeeper.Held.UNKNOWN

    /**
     * [modemMode] into low power, then waits until the modem says it is in it (0.1–0.6 s on an X52), or [LPM_SETTLE_MS]
     * where it does not say. A setting sent while it is still on its way there is refused, or taken with the modem left
     * without service.
     */
    private fun enterLowPower() {
        modemMode(lowPower = true)
        val until = android.os.SystemClock.elapsedRealtime() + LPM_SETTLE_MS
        while (true) {
            Thread.sleep(LPM_STEP_MS)
            val mode = runCatching {
                qmi.ensure()
                pipe.ask(QmiService.DMS, QmiModemMode.READ, waitMs = ONCE_WAIT_MS, close = true).reply?.let(QmiModemMode::of)
            }.getOrNull()
            if (mode == QmiModemMode.LOW_POWER || android.os.SystemClock.elapsedRealtime() >= until) return
        }
    }

    /**
     * Applies a switch the modem keeps per SIM ([ModemSwitch]) on that SIM's client, with the radio on; null on
     * success, else the error.
     */
    fun nasSwitch(switch: NasSwitch, slot: Int): SwitchFailure? = synchronized(controlLock) {
        qmi.ensure()
        if (switch.message !in SIM_SWITCHES) return SwitchFailure("not a switch for a SIM", false)
        val answer = pipe.ask(QmiService.NAS, QmiRequest(switch.message, switch.payload), simClient(slot + 1, sure = true), write = true, waitMs = ONCE_WAIT_MS)
        QmiForcing.failure(answer)?.let { SwitchFailure(it, QmiForcing.refused(answer)) }
    }

    /**
     * Applies a switch the modem takes only in low power (RadioSettings' live switches, the LTE category) for SIM
     * [slot], on that SIM's client; null on success, else the error. Refused there, it goes again on a client bound
     * to no SIM. An X52 takes LTE CA off on either SIM's client and on an unbound one alike, and drops CA on both SIMs.
     */
    fun lowPowerSwitch(switch: NasSwitch, slot: Int): SwitchFailure? = synchronized(controlLock) {
        qmi.ensure()
        if (switch.message !in LOW_POWER_SWITCHES) return SwitchFailure("not a switch for the modem", false)
        val request = QmiRequest(switch.message, switch.payload)
        val bound = pipe.ask(QmiService.NAS, request, simClient(slot + 1, sure = true), write = true, waitMs = ONCE_WAIT_MS)
        val answer = if (QmiForcing.refused(bound)) {
            com.efira.app.modem.ModemJournal.add("NAS 0x%04X on SIM %d's client: %s; sent on a client bound to no SIM".format(switch.message, slot + 1, QmiForcing.failure(bound)), slot)
            pipe.ask(QmiService.NAS, request, UNBOUND, write = true, waitMs = ONCE_WAIT_MS, close = true)
        } else bound
        QmiForcing.failure(answer)?.let { SwitchFailure(it, QmiForcing.refused(answer)) }
    }

    /** A network as the filter requests name it: MCC, MNC, and whether the MNC has three digits. */
    private fun QmiValues.network(mcc: Int, mnc: String) = value(0x01) {
        u16(mcc)
        u16(mnc.toInt())
        flag(mnc.length == 3)
    }

    /**
     * The LTE CA combinations filter for the SIM's current network: the network ("262 01") and the modem's filter text
     * for it ("" for none). Null if no network is known or the modem has no such filter.
     */
    fun caFilterRead(slot: Int): Pair<String, String>? = synchronized(controlLock) {
        val (mcc, mnc) = lastServing[slot] ?: return null
        val country = mcc.toIntOrNull() ?: return null
        if (mnc.toIntOrNull() == null) return null
        qmi.ensure()
        val frame = pipe.ask(QmiService.NAS, qmiRequest(0x00B5) { network(country, mnc) }, simClient(slot + 1), waitMs = ROUND_WAIT_MS).done ?: return null
        // A 16-bit length, then the text.
        val text = frame.read(0x10) { String(bytes(minOf(u16(), left)), Charsets.US_ASCII) }.orEmpty()
        "$mcc $mnc" to text
    }

    /** Sets that filter ([filter] in the modem's text; "" removes it). Null on success, else the error. */
    fun caFilterWrite(slot: Int, filter: String): String? = synchronized(controlLock) {
        val (mcc, mnc) = lastServing[slot] ?: return "no serving network"
        val country = mcc.toIntOrNull() ?: return "no serving network"
        if (mnc.toIntOrNull() == null) return "no serving network"
        // The modem's combination syntax: bands with class and layers joined by "-", each ended by ";".
        if (filter.length > 2_000 || !filter.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '-' || it == ';' }) return "not a filter the modem reads"
        qmi.ensure()
        val request = qmiRequest(0x00B4) {
            network(country, mnc)
            if (filter.isNotEmpty()) {
                value(0x10) {
                    u16(filter.length)
                    bytes(filter.toByteArray(Charsets.US_ASCII))
                }
            }
        }
        QmiForcing.failure(pipe.ask(QmiService.NAS, request, simClient(slot + 1, sure = true), write = true, waitMs = ONCE_WAIT_MS))
    }

    /**
     * Replies to payload-less NAS reads ([messages]) on the SIM's client: values by message; refused or unanswered
     * messages are absent.
     */
    fun nasGet(slot: Int, messages: List<Int>): Map<Int, Map<Int, ByteArray>> = synchronized(controlLock) {
        qmi.ensure()
        val answers = pipe.ask(QmiService.NAS, messages.map { QmiRequest(it) }, simClient(slot + 1), waitMs = ROUND_WAIT_MS)
        val read = LinkedHashMap<Int, Map<Int, ByteArray>>()
        messages.forEachIndexed { index, message -> answers[index].done?.let { read[message] = it.values } }
        read
    }

    /** Steps of [restartModem], reported via its callback. */
    enum class RestartStage { SYNCING_EFS, RELOADING_UECAP, RESTARTING, WAITING_MODEM, REATTACHING }

    /** Outcome of [flushEfs]: whether EFS was already clean, final sync state (null if unreported), and wait time. */
    data class EfsFlushResult(val alreadyClean: Boolean, val synced: Boolean?, val elapsedMs: Long)

    /**
     * Restarts only the modem (MPSS): syncs EFS, goes offline and injects an error over DIAG, so the kernel restarts
     * the crashed modem (subsystem restart). Only where the kernel says it restarts the modem alone
     * ([ModemRestartLevel]); otherwise the whole phone could go down. The error comes a second after the command and
     * the sync can take longer, so the modem is first asked whether it is done: while it says not yet, no restart; a
     * modem that doesn't say is restarted. On an X52: about 45 s without service (Wi-Fi drops briefly), the phone and
     * helpers stay up, the SIM returns by itself; DMS offline + reset rebooted the whole phone instead. Waits until
     * the modem answers over QMI again, then toggles the radio once. Null on success, else the error.
     */
    fun restartModem(onStage: (RestartStage) -> Unit = {}): String? = synchronized(controlLock) {
        restartRefusal()?.let { return it }
        onStage(RestartStage.SYNCING_EFS)
        val synced = runCatching { efsCommit() }.getOrNull()
            ?.await(SYNC_WAIT_MS, pause = { Thread.sleep(it) }, ask = { token -> runCatching { efsSynced(token) }.getOrNull() })
        if (synced == false) return "the modem is still writing its settings to flash and a restart now could lose them; try again in a moment"
        onStage(RestartStage.RESTARTING)
        diag.ensure()
        val reply = diag.request(JSONObject().put("cmd", "modem_restart"))
        if (!reply.optBoolean("ok")) return reply.optString("error", "the modem refused the restart")
        onStage(RestartStage.WAITING_MODEM)
        // The crash comes a second after the reply; the modem is then gone for a while.
        Thread.sleep(RESTART_GONE_MS)
        val until = System.currentTimeMillis() + RESTART_WAIT_MS
        while (System.currentTimeMillis() < until) {
            val back = runCatching { qmiRead(listOf("02:002D")).firstOrNull()?.ok == true }.getOrDefault(false)
            if (back) {
                onStage(RestartStage.REATTACHING)
                // It may also have forgotten the DIAG helper's log subscriptions (seen on an SM8550); the helper
                // also resubscribes by itself after a few seconds of silence.
                runCatching {
                    diag.ensure()
                    diag.request(JSONObject().put("cmd", "subscribe"))
                }
                // After a restart the modem may settle on GSM and stay there (seen on an X52): with the SIM
                // read, one low power and online cycle (as airplane mode does) makes it search for LTE again.
                Thread.sleep(RESTART_SIM_MS)
                runCatching {
                    modemMode(lowPower = true)
                    Thread.sleep(1_500)
                }
                runCatching { modemMode(lowPower = false) }
                return null
            }
            Thread.sleep(2_000)
        }
        "the modem did not answer within ${RESTART_WAIT_MS / 1000} s"
    }

    /** Cycles the radio via DIAG low power (mode 5) and back online (mode 4); safe regardless of restart level. */
    fun cycleRadio(): String? = synchronized(controlLock) {
        var failure: String? = null
        try {
            modemMode(lowPower = true)
            Thread.sleep(1_500)
        } catch (error: Exception) {
            failure = error.message ?: error.javaClass.simpleName
        } finally {
            runCatching { modemMode(lowPower = false) }.onFailure { failure = failure ?: (it.message ?: "online failed") }
        }
        failure
    }

    /** Starts an EFS flash sync and polls until complete or [waitMs] elapses. */
    fun flushEfs(waitMs: Long = SYNC_WAIT_MS): EfsFlushResult = synchronized(controlLock) {
        val commit = efsCommit()
        if (commit.done) return@synchronized EfsFlushResult(alreadyClean = true, synced = true, elapsedMs = 0L)
        val started = System.nanoTime()
        val synced = commit.await(waitMs, pause = { Thread.sleep(it) }, ask = { token -> runCatching { efsSynced(token) }.getOrNull() })
        EfsFlushResult(alreadyClean = false, synced = synced, elapsedMs = (System.nanoTime() - started) / 1_000_000)
    }

    /** Reads the kernel's modem recovery mode and whether it allows restarting the modem alone. */
    internal fun restartCheck(): ModemRestartLevel.Check =
        ModemRestartLevel.check(RootShell.run(ModemRestartLevel.PROBE)?.takeIf { it.code == 0 }?.out)

    /** Why the kernel would not restart the modem alone ([ModemRestartLevel]); null when it would. */
    fun restartRefusal(): String? = restartCheck().refusal

    /** The helper's ID of the running network scan; 0 when none. */
    private var scan = 0

    /**
     * Starts a network scan for a SIM (slot from 0) on [types] (modem mask: 1 GSM, 2 UMTS, 4 LTE). The modem answers
     * when done, 30–60 s later, on a separate client bound to the SIM; the helper serves other requests meanwhile
     * ([scanPoll]). Throws if the helper doesn't send it.
     */
    fun scanStart(slot: Int, types: Int) {
        qmi.ensure()
        scanCancel()
        scan = pipe.start(QmiService.NAS, qmiRequest(0x0021) { value(0x10) { u8(types) } }, open = listOf(QmiForcing.bind(slot + 1)), write = true, waitMs = SCAN_WAIT_MS)
    }

    /** Scan state: "running", "done" (with the reply), "timeout" or "none"; and its elapsed seconds. */
    fun scanPoll(): Triple<String, Int, NetworkScanResult?> {
        val late = pipe.late(scan)
        val state = when (late.state) {
            "waiting" -> "running"
            "gone" -> "none"
            else -> late.state
        }
        if (state != "running") scan = 0
        val result = late.answer?.takeIf { state == "done" }?.let { bytes ->
            val frame = QmiReply.parse(bytes)
            if (!frame.ok) throw IOException("the modem refused the scan (QMI error ${frame.error})")
            NetworkScanResult.of(frame)
        }
        return Triple(state, late.ms / 1000, result)
    }

    /** LTE cells in the modem's acquisition database for a SIM (slot from 0), most recent first (read-only). */
    fun knownCells(slot: Int): List<KnownCell> = AcqDb.parseLte(efsRead(AcqDb.ltePath(slot), 8192))

    /**
     * A SIM's whole-channel LTE lock (no PCI; slot from 0): the locked channels, from the NV item holding the lock
     * (`cell_restrict_opt_params`, SIM 2's with `_Subscription01`: u32 × 9, the two EARFCNs last, 2650 for none). For
     * SIM 1 the modem writes the item on entering low power, and [lteChannelLock] writes it too; SIM 2's is written
     * only by [lteChannelItem].
     */
    fun lteChannels(slot: Int = 0): List<Int> {
        val item = efsRead(channelItem(slot), 64)?.takeIf { it.size >= 36 } ?: return emptyList()
        return listOf(u32(item, 28), u32(item, 32)).filter { it != NO_CHANNEL && it in 0..262_143 }.distinct()
    }

    /**
     * Locks SIM 2's LTE to whole [channels] (one or two EARFCNs; empty releases). The modem's lock command names no SIM
     * and acts on SIM 1, so only SIM 2's copy of the item is written; the modem reads it at start, so the caller
     * restarts it. The first seven words are kept if the item exists, else 2, 0, 5, 30, 90, 0, 0; a single channel
     * fills both slots, as the modem writes SIM 1's. Releasing with no item writes nothing. Null when written, else
     * the error.
     */
    fun lteChannelItem(slot: Int, channels: List<Int>): String? = synchronized(controlLock) {
        val first = channels.getOrNull(0) ?: NO_CHANNEL
        val second = channels.getOrNull(1) ?: first
        val path = channelItem(slot)
        runCatching {
            val was = efsRead(path, 64)
            if (was == null && channels.isEmpty()) return@runCatching null
            val next = was?.takeIf { it.size >= 36 }?.copyOf() ?: ByteArray(36).also { item -> CHANNEL_WORDS.forEachIndexed { i, v -> put32(item, i * 4, v) } }
            put32(next, 28, first)
            put32(next, 32, second)
            efsWrite(path, next, item = true)
            efsCommit()
            null
        }.getOrElse { "the channel lock was not written (${it.message ?: it.javaClass.simpleName})" }
    }

    // ── GSM and 3G locks ──────────────────────────────────────────────────────────────────────────────────────────────

    private val items = object : OlderLocks.Files {
        override fun read(path: String, max: Int): ByteArray? = efsRead(path, max)
        override fun write(path: String, content: ByteArray) = efsWrite(path, content, item = true)
        override fun delete(path: String) = efsDelete(path)
    }
    private val olderLocks = OlderLocks(items)
    private val lteBlacklist = LteBlacklist(items)

    /** The LTE channels the SIM in [slot] must not camp on; null where the firmware has no such list, or it isn't known. */
    fun lteBlocked(slot: Int): List<Int>? = runCatching { lteBlacklist.held(slot) }.getOrNull()

    /** Writes [lteBlocked], read at the modem's start: the caller restarts it. */
    fun lteBlockItem(slot: Int, channels: List<Int>): String? = synchronized(controlLock) {
        runCatching {
            lteBlacklist.write(slot, channels)
            efsCommit()
            null
        }.getOrElse { "the blocked LTE channels were not written (${it.message ?: it.javaClass.simpleName})" }
    }

    /** The GSM and 3G locks of the SIM in [slot]; throws when the modem's files can't be read. */
    internal fun olderHeld(slot: Int): OlderLocks.Held = olderLocks.held(slot)

    /** Outcome of [gsmLock]: [read] false where the modem takes what was written only at its next start. */
    class GsmLockResult(val read: Boolean, val error: String?)

    /**
     * Locks the SIM in [slot] to GSM [channels] (empty releases) and has the modem read them: its radio off and on,
     * about two seconds without service on both SIMs. The modem reads the list then only if the SIM was on GSM as the
     * radio went off (seen on an X52: turned off while the SIM was still leaving LTE, it came back unlocked), so a SIM
     * just held to GSM is given [GSM_ARRIVE_MS] to get there.
     */
    fun gsmLock(slot: Int, channels: List<Int>): GsmLockResult = synchronized(controlLock) {
        try {
            olderLocks.writeGsm(slot, channels)
        } catch (failure: Exception) {
            return@synchronized GsmLockResult(read = false, "the GSM lock was not written (${failure.message ?: failure.javaClass.simpleName})")
        }
        if (!onGsm(slot, if (channels.isEmpty()) 0L else GSM_ARRIVE_MS)) {
            runCatching { efsCommit() }
            return@synchronized GsmLockResult(read = false, null)
        }
        GsmLockResult(read = true, inLowPower { efsCommit() })
    }

    /** Whether the SIM in [slot] has GSM service, full or limited, now or within [waitMs]. */
    private fun onGsm(slot: Int, waitMs: Long): Boolean {
        val until = android.os.SystemClock.elapsedRealtime() + waitMs
        while (true) {
            // TLV 0x12 of the system info: GSM's service status, 1 limited, 2 full.
            val status = runCatching { pipe.ask(QmiService.NAS, QmiRequest(0x004D), simClient(slot + 1), waitMs = ROUND_WAIT_MS).done?.read(0x12) { u8() } }.getOrNull()
            if (status == 1 || status == 2) return true
            if (android.os.SystemClock.elapsedRealtime() >= until) return false
            Thread.sleep(500)
        }
    }

    /** Writes the 3G lock of the SIM in [slot] ([OlderLocks.writeWcdma]), read at the modem's start: the caller restarts it. */
    fun wcdmaItem(slot: Int, channel: Int?, stay: Boolean): String? = synchronized(controlLock) {
        runCatching {
            olderLocks.writeWcdma(slot, channel, stay)
            efsCommit()
            null
        }.getOrElse { "the 3G lock was not written (${it.message ?: it.javaClass.simpleName})" }
    }

    private val gsmBlocks = GsmBlockMemory(context)
    private val gsmBlocksSentAt = HashMap<Int, Long>()

    /** The GSM cells the SIM in [slot] is told to avoid. */
    fun gsmBlocked(slot: Int): List<com.efira.app.modem.GsmCellId> = gsmBlocks.get(slot)

    /** Has the SIM in [slot] avoid exactly [cells]: ends the other bars and bars these. Null on success, else the error. */
    fun blockGsm(slot: Int, cells: List<com.efira.app.modem.GsmCellId>): String? = synchronized(controlLock) {
        val wanted = cells.distinct()
        if (wanted.size > GsmBlockMemory.MAX) return@synchronized "the list takes up to ${GsmBlockMemory.MAX} GSM cells"
        qmi.ensure()
        val refused = LinkedHashMap<com.efira.app.modem.GsmCellId, String>()
        for (cell in gsmBlocks.get(slot) - wanted.toSet()) barGsm(slot, cell, bar = false)?.let { refused[cell] = it }
        val taken = wanted.filter { cell -> barGsm(slot, cell, bar = true)?.also { refused[cell] = it } == null }
        gsmBlocks.set(slot, taken)
        gsmBlocksSentAt[slot] = android.os.SystemClock.elapsedRealtime()
        refused.entries.joinToString("; ") { (cell, why) -> "GSM ${cell.short}: $why" }.ifEmpty { null }
    }

    private fun barGsm(slot: Int, cell: com.efira.app.modem.GsmCellId, bar: Boolean): String? =
        QmiForcing.failure(pipe.ask(QmiService.NAS, QmiForcing.barGsm(cell, bar), simClient(slot + 1, sure = true), write = true, waitMs = QmiControl.CONTROL_WAIT_MS))

    /**
     * Bars the blocked GSM cells again every [GSM_BLOCK_AGAIN_MS]: the modem forgets them when it restarts, and takes
     * no notice of a bar while it searches. Never fails the reading.
     */
    private fun keepGsmBlocks() {
        for (slot in 0..1) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - (gsmBlocksSentAt[slot] ?: -GSM_BLOCK_AGAIN_MS) < GSM_BLOCK_AGAIN_MS) continue
            gsmBlocksSentAt[slot] = now
            val cells = gsmBlocks.get(slot).ifEmpty { continue }
            runCatching {
                pipe.ask(QmiService.NAS, cells.map { QmiForcing.barGsm(it, bar = true) }, simClient(slot + 1), write = true, waitMs = ROUND_WAIT_MS)
            }
        }
    }

    private fun channelItem(slot: Int) = if (slot == 0) CHANNEL_ITEM else CHANNEL_ITEM + "_Subscription01"

    /**
     * Locks LTE to [channels] (one or two EARFCNs, any cell) or releases (empty): low power, DIAG LTE command 0x07 with
     * both channels (one channel twice; refused while the radio is on), the item written so a restart keeps it, then
     * online ([enterLowPower]). Seen on an X52. Null on success, else the error.
     */
    fun lteChannelLock(channels: List<Int>): String? = synchronized(controlLock) {
        val first = channels.getOrNull(0) ?: NO_CHANNEL
        val second = channels.getOrNull(1) ?: first
        diag.ensure()
        var error: String? = null
        val radio = inLowPower {
            // Retried for up to 2 s until the modem accepts.
            val until = System.currentTimeMillis() + 2_000
            var reply: JSONObject
            do {
                reply = diag.request(JSONObject().put("cmd", "lte_lock").put("earfcn1", first).put("earfcn2", second).put("wide", 1))
                if (reply.optBoolean("ok")) break
                Thread.sleep(100)
            } while (System.currentTimeMillis() < until)
            if (!reply.optBoolean("ok")) {
                error = "the modem refused the channel lock (${reply.optString("rsp").ifEmpty { "no answer" }})"
            } else {
                efsRead(CHANNEL_ITEM, 64)?.takeIf { it.size >= 36 }?.let { item ->
                    val next = item.copyOf()
                    put32(next, 28, first)
                    put32(next, 32, second)
                    efsWrite(CHANNEL_ITEM, next, item = true)
                    efsCommit()
                }
            }
        }
        error ?: radio
    }

    private fun u32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun put32(b: ByteArray, at: Int, v: Int) {
        for (i in 0 until 4) b[at + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    fun scanCancel() {
        if (scan != 0) runCatching { pipe.drop(scan) }
        scan = 0
    }

    /** The modem's reply to one PDC request: response, indication, and further parts of a long list. */
    private data class PdcAnswer(val response: ByteArray?, val indication: ByteArray?, val further: List<ByteArray> = emptyList())

    /**
     * Sends PDC requests ("MMMM:<values in hex>", [Mbn]) on one client and returns each one's reply and following
     * indication (raw), in order. A list longer than one indication is requested again until the modem has no more;
     * the extra parts go with their request. [refused] gets the modem's reply to the indication registration if it
     * refused it (some modems do and answer the requests anyway).
     */
    private fun pdc(ops: List<String>, refused: ((String) -> Unit)? = null): List<PdcAnswer> {
        qmi.ensure()
        try {
            Mbn.registerRefusal(pipe.ask(QmiService.PDC, Mbn.REGISTER, waitMs = ONCE_WAIT_MS))?.let { refused?.invoke(it) }
            return ops.map { op ->
                val request = QmiRequest(op.substring(0, 4).toInt(16), hexToBytes(op.substringAfter(':', "")))
                fun ask() = pipe.ask(QmiService.PDC, listOf(request), waitMs = ONCE_WAIT_MS, indicationMs = Mbn.indicationMs(request.message)).first()
                val first = ask()
                val further = ArrayList<ByteArray>()
                var last = first.indication.takeIf { request.message == Mbn.LIST }
                while (last != null && Mbn.more(last) && further.size < LIST_PARTS) {
                    val next = ask()
                    val part = next.indication?.takeIf { next.done != null } ?: break
                    // The same configurations again: the modem restarted its list instead of continuing.
                    if (Mbn.sameList(part, first.indication ?: break)) break
                    further += part
                    last = part
                }
                PdcAnswer(first.bytes, first.indication, further)
            }
        } finally {
            runCatching { pipe.close(QmiService.PDC) }
        }
    }

    /** Carrier configurations (MBN) and which one each SIM uses (QMI PDC, read-only). Blocking. */
    fun mbnRead(): MbnState {
        var refusal: String? = null
        val answers = pdc(Mbn.listOps()) { refusal = it }
        val lists = answers.map { Mbn.indication(it.indication) }
        // No list at all: the modem didn't answer (an empty list still comes as one).
        if (lists[0] == null) throw IOException(listOfNotNull("the modem sent no list of configurations", refusal?.let { "registering: $it" }).joinToString("; "))
        // A modem with more than 25 configurations sends its list in parts.
        val software = (listOf(lists[0]) + answers[0].further.map { Mbn.indication(it) }).flatMap { Mbn.configs(it) }.filter { it.first == 1 }.distinctBy { Mbn.hex(it.second) }
        val (active1, pending1) = Mbn.selected(lists[2])
        val (active2, pending2) = Mbn.selected(lists[3])
        val platformId = Mbn.selected(lists[4]).first
        val infos = software.chunked(40).flatMap { chunk -> pdc(Mbn.infoOps(chunk)) }.map { Mbn.indication(it.indication) }
        val configs = software.mapIndexed { index, (_, id) -> Mbn.info(Mbn.hex(id), platform = false, tlvs = infos.getOrNull(index)) }
        val platform = platformId?.let { id ->
            val text = String(id, Charsets.UTF_8)
            MbnConfig(Mbn.hex(id), platform = true, name = null, version = null, size = null, path = text.takeIf { it.startsWith("/") })
        }
        return MbnState(
            software = configs,
            platform = platform,
            active = mapOf(0 to active1?.let(Mbn::hex), 1 to active2?.let(Mbn::hex)),
            pending = mapOf(0 to pending1?.let(Mbn::hex), 1 to pending2?.let(Mbn::hex)),
            defaultName = Mbn.defaultName(lists[5]),
            autoSelect = (0..1).associateWith { slot -> runCatching { efsRead(Mbn.autoSelectPath(slot), 16)?.firstOrNull()?.toInt()?.and(0xFF) }.getOrNull() },
        )
    }

    /**
     * Selects configuration [id] (hex) for the SIM in [slot]: deactivate the current one, select, activate. Takes
     * effect at once (a few seconds without service on an X52, nothing restarts). Null on success, else the
     * error.
     */
    fun mbnSelect(slot: Int, id: String): String? = synchronized(controlLock) {
        val answers = pdc(Mbn.selectOps(slot, hexToBytes(id)))
        val names = listOf("deactivate", "select", "activate")
        answers.forEachIndexed { index, (response, indication) ->
            val frame = response?.let { runCatching { QmiReply.parse(it) }.getOrNull() }
            // Deactivating when none is active is fine (QMI error).
            if (index == 0) return@forEachIndexed
            if (frame == null) return "no answer to ${names[index]}"
            if (!frame.ok) return "the modem refused ${names[index]} (QMI error ${frame.error})"
            val ind = Mbn.indication(indication)
            // The activation indication may not come: the modem is already restarting.
            if (index == 1 && ind != null && !Mbn.indicationOk(ind)) return "the modem refused ${names[index]}"
        }
        null
    }

    /**
     * Reads a modem file system file of at most [max] bytes (long ones in pieces); null if absent (an item at default).
     * [listed] is its size from the directory listing, for modems that return an item file only whole and by exact
     * length.
     */
    fun efsRead(path: String, max: Int = 65_536, listed: Int? = null): ByteArray? {
        diag.ensure()
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < max) {
            val body = JSONObject().put("cmd", "efs_read").put("path", path).put("max", minOf(max - out.size(), READ_PIECE))
            if (out.size() > 0) body.put("at", out.size())
            if (listed != null && listed >= 0) body.put("size", listed)
            val reply = diag.request(body)
            if (!reply.optBoolean("ok")) {
                if (reply.optInt("errno") == 2 && out.size() == 0) return null
                throw EfsFailure(reply.optString("error", "refused"), reply.optInt("errno"))
            }
            val piece = hexToBytes(reply.optString("hex"))
            out.write(piece)
            // An older helper without pieces sends no "end": its single reply is everything.
            if (piece.isEmpty() || reply.optBoolean("end", true)) break
        }
        return out.toByteArray()
    }

    /**
     * Detaches the SIM (slot from 0) from the packet network and reattaches it (QMI NAS, [QmiControl.reattach]:
     * detach, 2 s, attach). The modem rebuilds its capabilities and writes its band combinations (CaCombos); mobile
     * data drops for those seconds. Null when both steps succeeded, else the error. "No effect" means already in that
     * state: some modems (SM8550) reattach on their own during the pause, so the attach is sent once more to make
     * sure the SIM isn't left detached. Blocking: call off the main thread.
     */
    fun reattach(slot: Int): String? = synchronized(controlLock) {
        qmi.ensure()
        modem.reattach(slot + 1)
    }

    /**
     * Gets the modem to write its NR band combinations ([QmiControl.nrCycle]): NR is barred on the SIM's network (slot
     * from 0), the SIM detaches from LTE and reattaches by itself, and the bar is lifted. The modem rebuilds its NR
     * capabilities and writes the lists even on a network that never asks for NR, where [reattach] gets only the LTE
     * one. Null on success, else the error. Blocking: call off the main thread.
     */
    fun nrCycle(slot: Int): String? = synchronized(controlLock) {
        val (mcc, mnc) = serving[slot] ?: return "no serving network"
        val country = mcc.toIntOrNull() ?: return "no serving network"
        val network = mnc.toIntOrNull() ?: return "no serving network"
        qmi.ensure()
        modem.nrCycle(slot + 1, country, network, mnc.length == 3)
    }

    /** Tells the helper to exit when root reading is switched off. */
    fun shutdown() {
        Thread {
            runCatching { qmi.stop() }
            runCatching { diag.stop() }
        }.start()
    }

    /** PLMN locks the app set (ModemMonitor records them when sent), and when each SIM's was last checked. */
    private val plmnLocks = PlmnLockMemory(context)
    private val plmnLookedAt = HashMap<Int, Long>()
    private val plmnPutBackAt = HashMap<Int, Long>()

    /**
     * Restores a PLMN lock the app set when the modem forgets it: a radio restart (airplane mode) keeps manual
     * selection but drops the network, and the SIM returns home. Checked every [PLMN_LOOK_MS] per SIM with an app
     * lock, restored at most every [PLMN_AGAIN_MS], dropped when something else changed the selection. Never fails
     * the reading.
     */
    private fun keepPlmnLocks() {
        for (slot in 0..1) {
            val lock = plmnLocks.get(slot) ?: continue
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - (plmnLookedAt[slot] ?: 0L) < PLMN_LOOK_MS) continue
            plmnLookedAt[slot] = now
            runCatching {
                val answer = pipe.ask(QmiService.NAS, QmiSelection.REQUEST, simClient(slot + 1), waitMs = ROUND_WAIT_MS).reply ?: return@runCatching
                when (PlmnKeeper.held(lock, answer)) {
                    PlmnKeeper.Held.FORGOTTEN -> if (now - (plmnPutBackAt[slot] ?: 0L) >= PLMN_AGAIN_MS) {
                        plmnPutBackAt[slot] = now
                        val failure = control(slot) { held -> QmiForcing.requests(com.efira.app.modem.ForcingCommand.LockPlmn(lock.mcc, lock.mnc, lock.mncDigits), held) }.second
                        com.efira.app.modem.ModemJournal.add("PLMN lock $lock put back: the modem had forgotten the network (a radio restart)" + (failure?.let { " — $it" } ?: ""), slot)
                    }
                    PlmnKeeper.Held.CHANGED -> {
                        plmnLocks.set(slot, null)
                        com.efira.app.modem.ModemJournal.add("PLMN lock $lock no longer kept: the selection was changed elsewhere", slot)
                    }
                    else -> Unit
                }
            }
        }
    }

    /** Each SIM's (1, 2) last SIB1 and MIB logs, carried into the next rounds ([QmiReads.SIB1], [HeardCell]). */
    private val heardSib1 = HashMap<Int, ByteArray>()
    private val heardMib = HashMap<Int, ByteArray>()

    private fun remember(log: QcLogRaw) {
        when (log.code) {
            L3.LTE_RRC -> if (HeardCell.isSib1(log.payload)) heardSib1[log.sim] = log.payload
            L3.LTE_MIB_LOG -> heardMib[log.sim] = log.payload
        }
    }

    /** All raw logs the helper has kept since the last one seen here ([SignallingDrain]); both SIMs' together. */
    private fun signalling() {
        val listener = onLogs ?: return
        if (System.currentTimeMillis() < diagRetryAt) return
        if (diagNoLogs && !diagSipCap) return
        try {
            diag.ensure()
            val drained = SignallingDrain.drain(signallingSince) { since -> diag.request(JSONObject().put("cmd", "l3").put("since", since)) } ?: return
            val fresh = drained.logs
            signallingSince = drained.last
            // If a burst still overruns the ring, the log records how many were lost.
            if (drained.overwritten > 0) com.efira.app.modem.ModemJournal.add("Signalling: ${drained.overwritten} logs written over in the DIAG helper before they were read")
            for (log in fresh) remember(log)
            if (fresh.isNotEmpty()) listener(fresh)
            if (!diagNoLogs) {
                combos(listener)
                val level = rawDiag()
                rawStream.pull(diag, level > 0, all = level >= 2, sink = onDiag)
            }
        } catch (_: Exception) {
            // The statistics request reports helper problems; this one just waits for the next round.
        }
    }

    /**
     * Band combination logs the helper has kept since the last one seen here. They have their own ring (a flagship
     * modem writes several hundred packets at once, which overran the signalling ring), read one reply at a time until
     * empty and passed on as one batch, since the lists are rebuilt from each.
     */
    private fun combos(listener: (List<QcLogRaw>) -> Unit) {
        val fresh = ArrayList<QcLogRaw>()
        var dropped = -1
        for (turn in 0 until COMBO_REPLIES) {
            val reply = diag.request(JSONObject().put("cmd", "combos").put("since", combosSince))
            val raw = reply.optJSONArray("msgs") ?: break
            for (index in 0 until raw.length()) {
                val item = raw.optJSONObject(index) ?: continue
                val payload = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
                // This ring has its own sequence numbers, separate from the signalling ring's.
                fresh += QcLogRaw(COMBO_NUMBERS + item.optLong("n"), item.optLong("t"), item.optInt("sim", 1), item.optInt("code"), payload)
            }
            combosSince = reply.optLong("last", combosSince)
            dropped = reply.optInt("dropped", -1)
            if (!reply.optBoolean("more")) break
        }
        val now = System.currentTimeMillis()
        if (fresh.isNotEmpty()) combosAt = now
        // Logs the kernel dropped before the helper read them, while lists were arriving: why a list comes out short.
        if (dropped > droppedLogs && droppedLogs >= 0 && now - combosAt < DROPS_NEAR_MS) {
            com.efira.app.modem.ModemJournal.add("Combination lists: the kernel dropped ${dropped - droppedLogs} logs on the way (DCI, $dropped since the helper began)")
        }
        if (dropped >= 0) droppedLogs = dropped
        if (fresh.isNotEmpty()) listener(fresh)
    }

    /** The DIAG helper's reply for a SIM (1 or 2) as is; null if unreadable, without failing the round. */
    private fun stats(sim: Int): String? {
        val now = System.currentTimeMillis()
        if (now < diagRetryAt || now < diagStatsAt) return null
        return try {
            diag.ensure()
            val asked = JSONObject().put("cmd", "stats").put("sim", sim)
            // Such a modem serves the SIM with mobile data, which its logs do not name.
            if (diagNrModem != null) com.efira.app.modem.SimControl.dataSlot(context)?.let { asked.put("data", it + 1) }
            val line = diag.requestLine(asked)
            val reply = JSONObject(line)
            if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "refused"))
            reply.optString("no_logs").takeIf { it.isNotEmpty() }?.let { why ->
                commandsOnly(reply, why, now)
                return null
            }
            diagNoLogs = false
            diagSipCap = reply.optBoolean("sip_cap", false)
            diagStatsAt = 0L
            logsRetry.reset()
            DiagStats.parse(reply)
            diagQuiet = if (reply.has("quiet")) reply.optLong("quiet") else null
            diagLogs = reply.optLong("logs")
            // Memory-device mode status (always for an external modem, for the phone's own when the setting says so):
            // running, refused (another app holds it; DCI meanwhile) or ended. Logged, as it explains a debug archive.
            val md = reply.optString("md", "off")
            if (md != diagMd && md != "starting") com.efira.app.modem.ModemJournal.add("DIAG memory device: $md")
            if (md != "starting") diagMd = md
            reply.optJSONObject("nr_modem")?.let { beside ->
                val state = beside.optString("md")
                if (state != diagNrModem && state != "starting") {
                    val name = beside.optString("name").ifEmpty { "on processor 1" }
                    com.efira.app.modem.ModemJournal.add("DIAG: the 5G modem beside the chip's ($name): $state; read ${beside.optJSONArray("logs")} (session, DCI, left), its clock ${beside.optLong("shift")} ms off")
                }
                if (state != "starting" || diagNrModem == null) diagNrModem = state
            }
            // Running with a different choice than the current setting (changed since, or left from the last run):
            // the next round restarts it.
            val wanted = diagMdMode()
            if (reply.has("md_mode") && reply.optString("md_mode") != wanted) {
                com.efira.app.modem.ModemJournal.add("DIAG: the helper is started again to read ${if (wanted == "auto") "in memory-device mode" else "the phone's own modem over DCI"}")
                diag.stop()
                diagMd = "off"
            }
            // A modem that never joined the kernel's DIAG driver sends no log to any reader; the helper keeps checking
            // and says when it joins.
            diagAbsent = reply.optString("modem_diag") == "absent"
            if (diagAbsent) {
                if (diagProblem != MODEM_OFF_DIAG) {
                    com.efira.app.modem.ModemJournal.add("DIAG: $MODEM_OFF_DIAG (the driver's DCI list on the SoC and an external modem: ${reply.optJSONArray("dci_modem")}; a modem command over DCI on subsystem 0x13 and 0x3E: ${reply.optJSONArray("probe")}, 1007 = no peripheral registered it)")
                }
                diagProblem = MODEM_OFF_DIAG
            } else {
                diagProblem?.let { com.efira.app.modem.ModemJournal.add("DIAG back (it was: $it)") }
                diagProblem = null
            }
            line
        } catch (failure: Exception) {
            // No vendor libdiag, a layout the helper doesn't know, or the helper gone: retried later.
            val problem = failure.message ?: failure.javaClass.simpleName
            if (problem != diagProblem) com.efira.app.modem.ModemJournal.add("DIAG lost: $problem (no signalling, levels from QMI); tried again every ${DIAG_RETRY_MS / 1000} s")
            diagProblem = problem
            diagRetryAt = now + DIAG_RETRY_MS
            diagStatsAt = 0L
            diagNoLogs = false
            diagSipCap = false
            diagQuiet = null
            diagAbsent = false
            null
        }
    }

    /**
     * The helper got no DCI client (no DIAG device in the kernel, or no libdiag) and serves modem commands alone over
     * QRTR (modemd/diag_qrtr.h) and/or userspace IMS SIP capture (modemd/sip_cap.h): [diagProblem] says why logs are
     * missing. It is pinged every few seconds to keep it alive (idle, it exits, and each start needs root again). In
     * case a fresh helper would get logs after all, it is restarted at growing intervals ([LogsRetry]).
     */
    private fun commandsOnly(reply: JSONObject, why: String, now: Long) {
        val qrtr = reply.optJSONObject("qrtr")
        val qrtrFound = qrtr?.optBoolean("found", false) == true
        val sipOn = reply.optJSONObject("sip_cap")?.optBoolean("on", false) == true
        val active = ArrayList<String>(2)
        if (qrtrFound) active += "the modem's files and settings work, over QRTR"
        if (sipOn) active += "IMS SIP capture is active"
        val problem = if (active.isNotEmpty()) "no logs on this phone ($why); ${active.joinToString("; ")}" else "no logs on this phone ($why)"
        if (problem != diagProblem) {
            val way = qrtr?.takeIf { qrtrFound }?.let { " — QRTR node ${it.optInt("node")}, port ${it.optInt("port")}, DIAG instances ${it.optJSONArray("instances")?.join(" ").orEmpty()}" }.orEmpty()
            com.efira.app.modem.ModemJournal.add("DIAG: $problem$way")
        }
        diagProblem = problem
        diagNoLogs = true
        diagSipCap = sipOn
        diagStatsAt = now + COMMANDS_ONLY_ASK_MS
        diagQuiet = null
        diagAbsent = false
        if (logsRetry.due(android.os.SystemClock.elapsedRealtime(), reply.optBoolean("retry", true))) {
            com.efira.app.modem.ModemJournal.add("DIAG reads no logs: the helper is started again to try for them")
            diag.stop()
            diagNoLogs = false
            diagSipCap = false
            diagStatsAt = 0L
        }
    }

    /**
     * A DIAG helper silent while a SIM is on a cell is stopped ([DiagWatch]); the next round starts a new one. Not while
     * the modem is missing from the kernel's DIAG driver: a new helper would find the same, and this one keeps checking.
     */
    private fun watchDiag(onCell: Boolean) {
        if (diagAbsent) return
        val quiet = diagQuiet
        if (!diagWatch.due(android.os.SystemClock.elapsedRealtime(), quiet, diagLogs, onCell)) return
        com.efira.app.modem.ModemJournal.add("DIAG silent for ${(quiet ?: 0) / 1000} s on a cell ($diagLogs logs before): the helper is started again")
        diag.stop()
        diagQuiet = null
    }

    /** One round for every SIM: raw (as a log stores it), then decoded the same way as a replayed log. */
    private fun read(): Reading {
        val sims = ArrayList<QcSimRaw>()
        for (card in cards()) {
            val frames = try {
                round(card.slot + 1)
            } catch (_: IOException) {
                // The helper went away (idle exit, app update): start over.
                qmi.ensure()
                round(card.slot + 1)
            }
            // DIAG for all SIMs, selected or not: the log keeps both (the data SIM has the rates and errors).
            // Each SIM has its own window in the helper since helper version 8.
            val stats = stats(card.slot + 1)
            // The SIM's last SIB1 and MIB with its replies, for a cell QMI doesn't place (limited service).
            val heard = listOfNotNull(heardSib1[card.slot + 1]?.let { QmiReads.SIB1 to it }, heardMib[card.slot + 1]?.let { QmiReads.MIB to it })
            sims += QcSimRaw(card.slot, card.subscriptionId, card.carrier, card.known, frames + heard, stats)
        }
        signalling()
        keepPlmnLocks()
        keepGsmBlocks()
        val reading = QcDecode.reading(QcRaw(System.currentTimeMillis(), sims))
        if (reading is Reading.Cells) {
            serving = reading.snapshot.sims.mapNotNull { sim ->
                val cell = sim.primary ?: return@mapNotNull null
                sim.slot to ((cell.mcc ?: return@mapNotNull null) to (cell.mnc ?: return@mapNotNull null))
            }.toMap()
            lastServing.putAll(serving)
        }
        watchDiag(reading is Reading.Cells && reading.snapshot.sims.any { sim -> sim.primary?.rat.let { it == Rat.LTE || it == Rat.NR } })
        return reading
    }

    /** One SIM's QMI replies for a round by [QmiReads] key; failed reads are absent. */
    private fun round(sim: Int): Map<String, ByteArray> {
        val answers = pipe.ask(QmiService.NAS, ROUND, simClient(sim), waitMs = ROUND_WAIT_MS)
        val frames = LinkedHashMap<String, ByteArray>()
        QmiReads.ROUND.forEachIndexed { index, key -> answers[index].bytes?.let { frames[key] = it } }
        return frames
    }

    private class Card(val subscriptionId: Int, val slot: Int, val carrier: String, val known: Boolean)

    private companion object {
        /** modemd/efira-diagd.c HELPER_VERSION, bumped on every change; a running helper with another is replaced. */
        const val DIAG_HELPER_VERSION = "efira-135"

        /** [diagProblem] while the modem is missing from the kernel's DIAG driver. */
        const val MODEM_OFF_DIAG = "the modem is not connected to the phone's DIAG driver, so no app can read its logs on this system; levels come from QMI"

        /** Max bytes the helper reads from a file in one reply, and takes in one request (modemd/diag_efs.h). */
        const val READ_PIECE = 65_536
        /** Cap on the front end files: an X52's report is 27 KB, its scan 1.5 KB. */
        const val FRONT_END_MAX = 262_144
        const val WRITE_PIECE = 16_384
        const val HEX = "0123456789abcdef"

        /** Drops counted within this long after combo logs arrived are attributed to them. */
        const val DROPS_NEAR_MS = 30_000L

        /** modemd/efira-qmid.c VERSION, bumped the same way. */
        const val QMI_HELPER_VERSION = "7"

        val ROUND = QmiReads.ROUND.map { QmiRequest(it.toInt(16)) }

        /** Reply timeout: in a round (a down modem must not stall the page), and on a client opened for one job. */
        const val ROUND_WAIT_MS = 300
        const val ONCE_WAIT_MS = 1_500

        /** A network scan unanswered after this long is abandoned. */
        const val SCAN_WAIT_MS = 240_000

        /** Max further parts of a carrier configuration list (25 per part). */
        const val LIST_PARTS = 40

        /** The helper's NAS client bound to no SIM. */
        val UNBOUND = QmiPipe.Client(3)

        /** The UIM client that holds a logical channel to the card for one GET IDENTITY. */
        val SUCI_CLIENT = QmiPipe.Client(4)

        /** Switches the modem keeps per SIM, set with the radio on, and ones it takes only in low power. */
        val SIM_SWITCHES = setOf(0x00E7, 0x010B, 0x0118)
        val LOW_POWER_SWITCHES = setOf(0x00B0, 0x0158, 0x014B)

        /** Combo log replies read per round (about 192 KB each): a flagship's whole burst in one or two. */
        private const val COMBO_REPLIES = 48

        /** Combo log sequence numbers start here, clear of the signalling ring's. */
        private const val COMBO_NUMBERS = 1L shl 40
        const val DIAG_RETRY_MS = 30_000L

        /** Ping interval for a commands-only helper: sooner than its idle exit (watchdog, 15 s). */
        const val COMMANDS_ONLY_ASK_MS = 5_000L
        /** Minimum pause between readings, however long one took. */
        const val MIN_GAP_MS = 50L

        /** The NV item holding the whole-channel LTE lock, and the EARFCN that means none. */
        const val CHANNEL_ITEM = "/nv/item_files/modem/lte/rrc/efs/cell_restrict_opt_params"
        const val NO_CHANNEL = 2650

        /** The item's words before the channels, when written from scratch. */
        private val CHANNEL_WORDS = intArrayOf(2, 0, 5, 30, 90, 0, 0)

        /** The longest wait for low power, and how often the modem is asked for it ([enterLowPower]). */
        const val LPM_SETTLE_MS = 1_200L
        const val LPM_STEP_MS = 40L

        /** The longest wait for the flash sync before a modem restart (an X52 needs over 1.5 s for 40 KiB). */
        const val SYNC_WAIT_MS = 15_000L

        /** After a restart the modem isn't asked for this long, then asked until it answers. */
        const val RESTART_GONE_MS = 8_000L
        const val RESTART_WAIT_MS = 90_000L
        const val RESTART_SIM_MS = 12_000L

        /** How long a SIM just held to GSM may take to get there (an X52 did in 1–3 s). */
        const val GSM_ARRIVE_MS = 15_000L

        /** How often the blocked GSM cells are barred again. */
        const val GSM_BLOCK_AGAIN_MS = 60_000L

        /** How often a SIM's app-set PLMN lock is checked, and the minimum gap between two restores. */
        const val PLMN_LOOK_MS = 10_000L
        const val PLMN_AGAIN_MS = 30_000L

        /** Tries to put a PLMN lock back after the radio was off, and the time before the modem is asked for it. */
        const val PLMN_TRIES = 5
        const val PLMN_TRY_MS = 60L
    }

    /**
     * SIMs as the phone lists them (Android subscription IDs) when the app has the permission; without it both modem
     * subscriptions are tried. The modem's first subscription is slot 1. Each SIM is named by its current network,
     * never its provider (an eSIM reseller, the home network while roaming).
     */
    @SuppressLint("MissingPermission")
    private fun cards(): List<Card> {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val subscriptions = context.getSystemService(SubscriptionManager::class.java)
        val telephony = context.getSystemService(TelephonyManager::class.java)
        fun network(id: Int): String = runCatching { telephony?.createForSubscriptionId(id)?.networkOperatorName }.getOrNull().orEmpty()
        val listed = if (granted) com.efira.app.modem.SimSlots.active(subscriptions) else emptyList()
        if (listed.isNotEmpty()) {
            return listed.filter { it.simSlotIndex in 0..1 }.sortedBy { it.simSlotIndex }
                .map { Card(it.subscriptionId, it.simSlotIndex, network(it.subscriptionId), known = true) }
        }
        // MIUI returns an empty SIM list even with the permission: ask each slot separately, as AOSP
        // does, so forcing still gets the SIM's own ID.
        return (0..1).map { slot ->
            val id = if (granted) SimSlots.subscription(subscriptions, slot) else null
            val own = id?.let { runCatching { telephony?.createForSubscriptionId(it) }.getOrNull() }
            if (id == null || own == null || own.simState != TelephonyManager.SIM_STATE_READY) return@map Card(slot + 1, slot, "", known = false)
            Card(id, slot, network(id), known = true)
        }
    }
}

/** What [QualcommSource.details] read: the modem, the SIM's IMS, the SIM's files (each null if unanswered). */
class ModemDetails(
    val dms: DmsInfo?,
    val ims: ImsStatus?,
    val sim: SimFiles?,
    val at: Long,
    /** Whether the modem holds its logging license ([QualcommSource.diagLicense]); null if it doesn't say. */
    val diagLicense: Boolean? = null,
    /** What limits transmit power (SAR, thermal mitigation, temperatures); null if not read. */
    val limits: TxLimits? = null,
    /** Current modem policy (policyman); null if not read. */
    val policy: ModemPolicy? = null,
    val rfFrontEnd: RfFrontEnd? = null,
)

/** The modem's license status: 0 present, above 0 absent, below 0 (an error) unknown. */
internal fun licenseHeld(status: Int): Boolean? = if (status < 0) null else status == 0

/** The modem failed to list or read a file system path: what failed, and its errno. */
class EfsFailure(val what: String, val errno: Int) : IOException(
    "$what failed: " + when (errno) {
        2 -> "nothing is there"
        13 -> "the modem does not allow it"
        17 -> "it is there already"
        20 -> "not a folder"
        21 -> "a folder"
        28 -> "no room left"
        39 -> "the folder is not empty"
        else -> "errno $errno"
    },
)

/**
 * The modem's reply on the flash sync a commit started: [done] if nothing was left to sync, else a [token] to poll it
 * with (null if the modem or an older helper gives none).
 */
class EfsSync(val done: Boolean, val token: Long?) {
    /**
     * Whether it reached flash, polling the modem with [ask] for up to [waitMs] ([now] and [pause] in ms): true once it
     * has, false while the modem says not yet, null when it doesn't say (no token, or no answer to [ask]).
     */
    internal inline fun await(
        waitMs: Long, pause: (Long) -> Unit, ask: (Long) -> Boolean?, now: () -> Long = { System.nanoTime() / 1_000_000 },
    ): Boolean? {
        if (done) return true
        val token = token ?: return null
        val until = now() + waitMs
        var said: Boolean? = null
        while (true) {
            val synced = ask(token)
            if (synced == true) return true
            if (synced == false) said = false
            if (now() >= until) return said
            pause(400)
        }
    }
}

/** A DIAG command the modem rejected, by its reply's first byte: 0x42 means locked until the SPC is sent. */
class DiagRefusal(val code: Int) : IOException(
    when (code) {
        0x13 -> "the modem does not know the command"
        0x14 -> "the modem does not take these parameters"
        0x15 -> "the modem does not take this length"
        0x18 -> "the modem does not take it in this mode"
        0x42 -> "locked: the modem wants its service programming code first"
        else -> "the modem turned it down (0x%02X)".format(code)
    },
) {
    val locked: Boolean get() = code == 0x42
}
