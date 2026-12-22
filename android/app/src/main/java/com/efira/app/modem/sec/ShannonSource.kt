package com.efira.app.modem.sec

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.efira.app.modem.Reading
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RootHelper
import com.efira.app.modem.qc.hexToBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONObject
import java.io.IOException

/**
 * Reads a Samsung Shannon (Exynos) modem (Pixel 6 and later with an Exynos modem, Samsung Exynos phones) with root
 * through its diagnostic monitor. Four times a second (about as often as the modem reports throughput and carriers)
 * the helper (modemd/efira-sdmd.c) is asked for the last packet of each item and the signalling since the last round.
 * The helper stops the vendor's DM daemon while it reads and restarts it on exit. Nothing is written to the modem but
 * the diagnostic session's own start and stop.
 *
 * [readings] throws [com.efira.app.modem.qc.RootFailure] when there is no root or the helper cannot reach the modem.
 */
class ShannonSource(
    private val context: Context,
    /** Raw frame logging for [onDiag]: 0 (the default) is off. */
    private val rawDiag: () -> Int = { 0 },
) {
    private val helper = RootHelper(context, asset = "modem/efira-sdmd", process = "efira-sdmd", socketName = "efira_sdm", version = HELPER_VERSION)

    /** Raw signalling since the last round, in the modem's order (decoded by SdmDecode.log). */
    @Volatile
    var onLogs: ((List<QcLogRaw>) -> Unit)? = null
    private var signallingSince = 0L

    /** Every raw frame from the modem while [rawDiag] is on (every item of every group is requested then). */
    @Volatile
    var onDiag: ((com.efira.app.modem.log.DiagRecord) -> Unit)? = null
    private val rawStream = com.efira.app.modem.qc.RawStream(com.efira.app.modem.log.DiagRecord.SHANNON)

    /** The NR throughput report before the last, so the decoder can split a second the modem counted twice. */
    private val lastReports = SdmLastReports()

    /** 3G broadcast each SIM heard, to identify the 3G serving cell (network, LAC, cell). */
    private val broadcast = UmtsBroadcast()

    /**
     * Decoder state carried from reading to reading: the readings are decoded with it here, and the signalling of the
     * log being written ([com.efira.app.modem.log.ModemSession.live] takes it), in one order.
     */
    val decoding = SdmState()

    /**
     * Per slot: the 3G carrier (UARFCN) the SIM was on in the last round (null: not on 3G), and the time from which
     * heard broadcasts count for it: the round before the change was seen, since the phone reads a new cell's broadcast
     * before the modem's basic information names its carrier.
     */
    private val umtsCarriers = HashMap<Int, Pair<Int?, Long>>()

    /** The codec bandwidth of a call, on a Pixel ([ImsCodecLog]). */
    private val imsCodec = if (ShannonNv.pixel) ImsCodecLog() else null

    /** Time of the last round. */
    private var lastRoundAt = 0L

    /** The modem clock last passed on (SdmRaw.CLOCK): its time and tick. */
    private var clockSent: Pair<Long, Long>? = null

    /** The modem's interface version (major × 100 + minor) and firmware, as the helper read them at start. */
    @Volatile
    private var icd = 0

    @Volatile
    var firmware: String? = null
        private set

    /** Elapsed time the helper's session started, and whether the modem has sent an item since. */
    private var sessionAt = 0L
    private var modemAnswered = false

    /** Emits a reading every [intervalMs], re-read each round since the setting can change. */
    fun readings(intervalMs: () -> Long = { 1_000 }): Flow<Reading> = flow {
        helper.ensure()
        hello()
        fresh()
        try {
            while (true) {
                val started = android.os.SystemClock.elapsedRealtime()
                read()?.let { emit(it) }
                delay((intervalMs() - (android.os.SystemClock.elapsedRealtime() - started)).coerceAtLeast(MIN_GAP_MS))
            }
        } finally {
            // Unpolled, the helper closes the session, restarts the vendor's daemon and exits within seconds.
            helper.close()
        }
    }.flowOn(Dispatchers.IO)

    /** Stops the helper when root reading is switched off. */
    fun shutdown() {
        Thread { runCatching { helper.stop() } }.start()
    }

    private fun fresh() {
        sessionAt = android.os.SystemClock.elapsedRealtime()
        modemAnswered = false
    }

    private fun hello() {
        val reply = helper.request(JSONObject().put("cmd", "version"))
        firmware = reply.optString("fw").ifEmpty { null }
        icd = reply.optString("icd").split('.').let { parts -> (parts.getOrNull(0)?.toIntOrNull() ?: 0) * 100 + (parts.getOrNull(1)?.toIntOrNull() ?: 0) }
    }

    /** Null while the modem has not answered the new session yet. */
    private fun read(): Reading? {
        // The helper knows version and firmware only once the modem answers the session start, which can come after the
        // first request (seen on a Tensor G5): ask again until known.
        if (icd == 0) runCatching { hello() }
        val reply = try {
            helper.request(JSONObject().put("cmd", "state"))
        } catch (_: IOException) {
            // The helper exited (idle timeout, app update): start over.
            helper.ensure()
            hello()
            fresh()
            helper.request(JSONObject().put("cmd", "state"))
        }
        val answered = android.os.SystemClock.elapsedRealtime()
        val byRadio = HashMap<Int, HashMap<Int, SdmItem>>()
        val list = reply.optJSONArray("items")
        if (list != null) for (index in 0 until list.length()) {
            val item = list.optJSONObject(index) ?: continue
            val bytes = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
            byRadio.getOrPut(item.optInt("r")) { HashMap() }[SdmRaw.key(item.optInt("g"), item.optInt("c"))] =
                SdmItem(item.optLong("age").coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), bytes)
        }
        // The first round after the session starts can come before the modem's first answer: no items for any SIM,
        // which would read as no service. Up to FIRST_ANSWER_MS; a modem that stays silent longer has none to give.
        if (byRadio.isNotEmpty()) modemAnswered = true
        else if (!modemAnswered && answered - sessionAt < FIRST_ANSWER_MS) return null
        // Signalling first: the 3G broadcast in it identifies this round's cells.
        signalling()
        val now = System.currentTimeMillis()
        val cards = cards()
        val sims = ArrayList<SdmSimRaw>()
        // Items the modem sends without a SIM (radio 0: NR physical layer statistics and scheduler records) go to each
        // SIM; the decoder assigns them to the SIM the statistics name (SdmDecode.NR_DOWNLINK_SIM).
        var shared = byRadio[0].orEmpty()
        // The helper reports RTP for a few seconds past its last packet.
        val media = listOf(3, 4).any { (shared[SdmRaw.key(0x83, it)]?.ageMs ?: Int.MAX_VALUE) < RTP_FRESH_MS }
        imsCodec?.item(media, now)?.let { shared = shared + (SdmDecode.imsCodecKey to it) }
        // The modem's radio 1 is the first SIM slot.
        for (slot in shownSlots(cards.map { it.slot }, (0..1).filter { !byRadio[it + 1].isNullOrEmpty() })) {
            val card = cards.firstOrNull { it.slot == slot }
            val own = byRadio[slot + 1].orEmpty()
            var items = lastReports.add(slot, shared + own, answered)
            // On 3G: the cell broadcast the SIM heard since moving to its carrier. In a connection the carrier changes
            // without a new broadcast read (DC-HSDPA, handover): the cell stays the one the connection started on.
            val carrier = SdmDecode.umtsCarrier(items, icd)
            val connected = SdmDecode.umtsConnected(items)
            val before = umtsCarriers[slot]
            if (before == null || before.first != carrier) {
                val kept = before != null && connected && before.first != null && carrier != null
                umtsCarriers[slot] = carrier to (if (before == null) 0L else if (kept) before.second else lastRoundAt - 500)
            }
            val heard = carrier?.let { broadcast.item(slot + 1, card?.network, it, umtsCarriers[slot]!!.second, now, keep = !connected) }
            if (heard != null) items = items + (SdmDecode.umtsHeardKey to heard)
            sims += SdmSimRaw(slot, card?.subscriptionId ?: (slot + 1), card?.carrier.orEmpty(), card != null, items)
        }
        lastRoundAt = now
        return SdmDecode.reading(SdmRaw(now, icd, sims), decoding)
    }

    /** Signalling the helper kept since the last one seen here, both SIMs together. */
    private fun signalling() {
        try {
            val reply = helper.request(JSONObject().put("cmd", "l3").put("since", signallingSince))
            val raw = reply.optJSONArray("msgs") ?: return
            val fresh = ArrayList<QcLogRaw>(raw.length() + 1)
            // The modem clock, when the helper has read it anew; first, so the batch's last stays a message.
            reply.optJSONObject("clock")?.let { it.optLong("t") to it.optLong("k") }?.takeIf { it.first > 0 && it != clockSent }?.let { (at, tick) ->
                clockSent = at to tick
                fresh += SdmRaw.clock(at, tick)
            }
            for (index in 0 until raw.length()) {
                val item = raw.optJSONObject(index) ?: continue
                val payload = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
                // "k": the modem's timestamp of the packet (helper v34 and later).
                val tick = if (item.has("k")) item.optLong("k") else null
                val log = QcLogRaw(item.optLong("n"), item.optLong("t"), item.optInt("r", 1), SdmRaw.signalCode(item.optInt("g"), item.optInt("c")), payload, tick)
                SdmDecode.umtsBroadcastBlock(log)?.let { broadcast.heard(log.sim, log.at, it) }
                fresh += log
            }
            signallingSince = reply.optLong("last", signallingSince)
            if (fresh.isNotEmpty()) onLogs?.invoke(fresh)
            rawStream.pull(helper, rawDiag() > 0, all = false, sink = onDiag)
        } catch (_: Exception) {
            // The next round asks again.
        }
    }

    /** [network]: MCC+MNC of the SIM's current network ("26202"), else the SIM's own; empty if unknown. */
    private class Card(val subscriptionId: Int, val slot: Int, val carrier: String, val network: String)

    @SuppressLint("MissingPermission")
    private fun cards(): List<Card> {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        if (!granted) return emptyList()
        val listed = com.efira.app.modem.SimSlots.active(context.getSystemService(SubscriptionManager::class.java))
        val telephony = context.getSystemService(TelephonyManager::class.java)
        // The current network's name, not the provider's (an eSIM seller, the home network while roaming).
        fun network(id: Int) = runCatching { telephony?.createForSubscriptionId(id)?.networkOperatorName }.getOrNull().orEmpty()
        // Without service the phone names no network: use the SIM's own (while searching the modem hears others).
        fun plmn(id: Int) = runCatching { telephony?.createForSubscriptionId(id)?.let { it.networkOperator.orEmpty().ifEmpty { it.simOperator.orEmpty() } } }.getOrNull().orEmpty()
        return listed.filter { it.simSlotIndex in 0..1 }.map { Card(it.subscriptionId, it.simSlotIndex, network(it.subscriptionId), plmn(it.subscriptionId)) }
    }

    companion object {
        /** Minimum pause between readings, however long one took. */
        private const val MIN_GAP_MS = 50L

        /** The helper sums RTP once a second. */
        private const val RTP_FRESH_MS = 1_500

        /** The modem answers a new session within 0.5–0.8 s (Exynos 5123, Exynos 5400). */
        private const val FIRST_ANSWER_MS = 3_000L

        /** modemd/efira-sdmd.c's VERSION; bumped whenever what it requests from the modem or returns changes. */
        const val HELPER_VERSION = "60"

        /**
         * SIM slots a reading includes: those the phone lists, once it lists any. A slot without a SIM (card removed,
         * SIM disabled) is left out even though its radio reports cells: the modem still camps it on any network for
         * emergency calls and measures it (Exynos 5400: SIM 1 on Vodafone.de with only the eSIM in). Only while the
         * phone lists none (no permission, a vendor's empty SIM list) do the modem's [reporting] radios decide.
         */
        fun shownSlots(listed: Collection<Int>, reporting: Collection<Int>): List<Int> =
            (if (listed.isNotEmpty()) listed else reporting).filter { it in 0..1 }.distinct().sorted()

        /**
         * True if the modem is most likely a Shannon: a Google Tensor (Pixel 6–10) or Samsung Exynos chip. A Pixel 11's
         * modem is MediaTek (MediatekSource.onTensor). Android names the chip maker from 12 on; before that, the board
         * name gives Exynos away.
         */
        fun likely(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val maker = Build.SOC_MANUFACTURER.lowercase()
                if (maker.contains("qti") || maker.contains("qualcomm") || maker.contains("mediatek") || maker == "mtk") return false
                if (maker.contains("google") || maker.contains("samsung")) return !com.efira.app.modem.mtk.MediatekSource.onTensor()
            }
            val board = (Build.HARDWARE + " " + Build.BOARD).lowercase()
            return board.contains("exynos") || board.startsWith("s5e") || board.contains("universal")
        }

        /**
         * [likely] for the phone a log was written on, by its chip and modem firmware as the log names them
         * (com.efira.app.modem.log.LogMeta: "Google Tensor G4" with "g5400c-…", "Samsung s5e9925"; a board name before
         * Android 12). False where the log names no chip.
         */
        fun likely(chip: String?, baseband: String?): Boolean {
            val named = chip?.trim()?.lowercase() ?: return false
            if (named.startsWith("google")) return !com.efira.app.modem.mtk.MediatekSource.mediatekRadio("", baseband.orEmpty(), chip.trim().substringAfter(' '))
            if (named.startsWith("samsung")) return true
            return named.contains("exynos") || named.startsWith("s5e") || named.contains("universal")
        }
    }
}
