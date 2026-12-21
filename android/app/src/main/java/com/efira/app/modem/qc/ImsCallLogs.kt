package com.efira.app.modem.qc

import com.efira.app.modem.ImsVoice
import org.json.JSONObject

/**
 * The modem's own word on an IMS call, told on each change of its state (MediaTek "IMS Call Status Event", 0x2200):
 * where the call stands and, once it is over, why. [status]: [INACTIVE], [ACTIVE], [ATTEMPTING], [HOLD], [RINGING].
 * [cause] is how the state changed: 0 not told, 1 normal clearing, 2 call failed, 3 call dropped, 4 retried (some
 * causes in the 183 Session Progress make the modem try the call again another way). [reason]: 0 ended by the network
 * without a reason, 1–999 the cause in the Reason header of the network's end, 1000 ended by the phone, 1001 and 1002
 * SIP Timer H and B, 1003 refused for a call on the other SIM. [sipError] is the SIP status that failed the call,
 * [endReason] the modem's own end reason (see [why]), [text] the Reason header's text.
 */
class ImsCallState(
    override val number: Long, override val at: Long, override val sim: Int,
    val status: Int, val outgoing: Boolean?, val access: ImsVoice?, val cause: Int?, val reason: Int?, val sipError: Int?, val endReason: Int?,
    val text: String?,
) : ModemLog {
    /** Who ended the call; null where the modem does not say. */
    val side: String? get() = when (reason) {
        in 0..999 -> "by the network"
        in 1000..1003 -> "by the phone"
        else -> null
    }

    /** Why the call ended, in words: the modem's end reason, else its reason code, the failing SIP status, the Reason text. */
    val why: List<String> get() {
        val named = endReason?.let(END_REASONS::get)
        val coded = when (reason) {
            1001 -> "SIP Timer H expired"
            1002 -> "SIP Timer B expired"
            1003 -> "refused for a call on the other SIM"
            in 1..999 -> "cause $reason"
            else -> null
        }
        return listOfNotNull(named ?: coded, sipError?.let { "SIP $it" }, text)
    }

    companion object {
        const val INACTIVE = 0
        const val ACTIVE = 1
        const val ATTEMPTING = 2
        const val HOLD = 3
        const val RINGING = 4

        const val NORMAL_CLEARING = 1
        const val FAILED = 2
        const val DROPPED = 3
        const val RETRIED = 4

        /** The modem's end reasons (0 none and 10, the user hanging up, say nothing more than [side]). */
        private val END_REASONS = mapOf(
            1 to "SIP Timer H expired", 2 to "SIP Timer B expired", 3 to "refused for a call on the other SIM", 4 to "on 2G/3G", 5 to "moved to 2G/3G",
            6 to "no RTP", 7 to "codec not supported", 8 to "rejected by the user", 9 to "already two calls", 11 to "no answer",
            12 to "joined a conference", 13 to "another call being set up", 14 to "VoLTE off", 15 to "no IMS voice over PS", 16 to "session expired",
            17 to "QoS not matching", 18 to "coverage lost", 19 to "low battery", 20 to "video over Wi-Fi without LTE or NR", 21 to "RTP expired",
            22 to "RTCP expired", 23 to "precondition timeout", 24 to "video upgrade", 25 to "SSAC barring", 26 to "on a 1x call",
            27 to "a 1x call being set up", 28 to "setup timed out", 29 to "VoWiFi off", 30 to "RTT on", 31 to "SIP response timeout",
            32 to "unwanted call (607)", 33 to "redirection failed", 34 to "ringback timeout", 35 to "refused for a call on the other SIM",
            36 to "out of service", 37 to "user busy",
        )
    }
}

/** [ImsCallState] in a log: a small JSON under a code of its own, so a replayed log gives the same call events. */
object ImsCallLogs {
    const val CODE = 0x9310

    fun raw(state: ImsCallState): QcLogRaw {
        val o = JSONObject().put("s", state.status)
        state.outgoing?.let { o.put("o", it) }
        state.access?.let { o.put("a", it.key) }
        state.cause?.let { o.put("c", it) }
        state.reason?.let { o.put("r", it) }
        state.sipError?.let { o.put("e", it) }
        state.endReason?.let { o.put("x", it) }
        state.text?.let { o.put("t", it) }
        return QcLogRaw(state.number, state.at, state.sim, CODE, o.toString().toByteArray(Charsets.UTF_8))
    }

    fun log(raw: QcLogRaw): ImsCallState? = runCatching {
        val o = JSONObject(String(raw.payload, Charsets.UTF_8))
        fun int(key: String) = if (o.has(key)) o.getInt(key) else null
        ImsCallState(
            raw.number, raw.at, raw.sim, o.getInt("s"), if (o.has("o")) o.getBoolean("o") else null, int("a")?.let { key -> ImsVoice.entries.firstOrNull { it.key == key } },
            int("c"), int("r"), int("e"), int("x"), o.optString("t").ifEmpty { null },
        )
    }.getOrNull()
}
