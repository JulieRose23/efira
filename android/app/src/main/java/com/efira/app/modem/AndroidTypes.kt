package com.efira.app.modem

import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import com.efira.app.modem.shizuku.Hidden
import com.efira.app.modem.shizuku.NetworkTypes
import java.util.concurrent.TimeUnit

/**
 * Sets a SIM's technologies through Android: the allowed network types for the user reason (the system's preferred
 * network type). Telephony re-sends that choice to the modem whenever it sees fit; an SM8850 with Samsung firmware does
 * so on every subscription record change, IMS registration included, so technologies written to its modem directly
 * (QMI) silently revert. Set here, the choice telephony re-sends is the same.
 *
 * Written as the shell user (`su 2000`; apps may not) via `service call`, Android 12+. The phone's choice from before
 * the app's first change is kept per subscription: requests are expressed in its types ([NetworkTypes.within]) and
 * [Ask.OWN] restores it. A choice made elsewhere since (system settings) replaces the kept one.
 */
internal class AndroidTypes(
    context: Context,
    private val shell: (String) -> String = ::asShell,
    private val subscription: (Int) -> Int? = { slot -> SimSlots.subscription(context.getSystemService(SubscriptionManager::class.java), slot) },
) {
    private val prefs = context.getSharedPreferences("forcing_android_types", Context.MODE_PRIVATE)

    /** What to request of Android's choice. */
    enum class Ask {
        /** These technologies and no others. */
        THESE,

        /** The phone's whole own choice plus any requested technologies it lacks. */
        ALL,

        /** The phone's own choice from before the app's changes; technologies the phone keeps off stay off. */
        OWN,
    }

    /** Result of [set]. */
    sealed class Outcome {
        /**
         * Android now holds [mask] for the user reason. [told]: it held another ([was]) before, so telephony passes
         * this one to the modem; false when it was already the choice.
         */
        data class Held(val mask: Long, val was: Long, val told: Boolean) : Outcome()

        /** Android cannot or would not hold it; [why] goes to the app's log. */
        data class Not(val why: String) : Outcome()
    }

    /**
     * Makes Android hold [wanted] for the SIM in [slot] (0-based), per [ask]. Blocks: two shell calls, the second waits
     * for the radio's reply.
     */
    fun set(slot: Int, wanted: Set<Rat>, ask: Ask): Outcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return Outcome.Not("Android ${Build.VERSION.RELEASE}: the choice is set this way from Android 12 on")
        if (wanted.isEmpty()) return Outcome.Not("no technology asked for")
        val sub = subscription(slot) ?: return Outcome.Not("no subscription in slot ${slot + 1}")
        val get = number(GET) ?: return Outcome.Not("this Android has no $GET")
        val set = number(SET) ?: return Outcome.Not("this Android has no $SET")
        val now = maskIn(shell("service call phone $get i32 $sub i32 ${NetworkTypes.USER}")) ?: return Outcome.Not("Android does not tell the SIM's network types")
        val plan = plan(now, prefs.takeIf { it.contains(ours(sub)) }?.getLong(ours(sub), 0), prefs.takeIf { it.contains(before(sub)) }?.getLong(before(sub), 0), wanted, ask)
        if (plan.mask != now) taken(shell("service call phone $set i32 $sub i32 ${NetworkTypes.USER} i64 ${plan.mask}"))?.let { return Outcome.Not(it) }
        prefs.edit().apply {
            // Back to the phone's own choice: nothing of the app's left to remember.
            if (plan.mask == plan.own) remove(ours(sub)).remove(before(sub)) else putLong(ours(sub), plan.mask).putLong(before(sub), plan.own)
        }.apply()
        return Outcome.Held(plan.mask, now, told = plan.mask != now)
    }

    /** Whether Android has the SIM in [slot]: not for some seconds after a modem restart. */
    fun present(slot: Int): Boolean = subscription(slot) != null

    private fun ours(sub: Int) = "ours.$sub"

    private fun before(sub: Int) = "before.$sub"

    /** The choice to set ([mask]) and the phone's own choice it derives from ([own]). */
    internal class Plan(val mask: Long, val own: Long)

    companion object {
        private const val TELEPHONY = "com.android.internal.telephony.ITelephony"
        private const val GET = "getAllowedNetworkTypesForReason"
        private const val SET = "setAllowedNetworkTypesForReason"

        /** Covers a read, and a write the radio answers before the call returns. */
        private const val WAIT_MS = 10_000L

        private fun number(call: String): Int? = runCatching { Hidden.number(TELEPHONY, call) }.getOrNull()

        /**
         * Android's choice is [now]. That is the phone's own unless it is still the app's last ([ours]); then the
         * phone's own is the one kept from before ([before]). The result expresses [wanted] in the phone's own types,
         * per [ask].
         */
        internal fun plan(now: Long, ours: Long?, before: Long?, wanted: Set<Rat>, ask: Ask): Plan {
            val own = if (ours == now && before != null) before else now
            val mask = when (ask) {
                Ask.THESE -> NetworkTypes.within(own, wanted)
                Ask.ALL -> NetworkTypes.within(own, wanted, whole = true)
                Ask.OWN -> own
            }
            return Plan(mask, own)
        }

        /** The mask from `service call phone` output of [GET]; null when there is none (exception, no reply). */
        internal fun maskIn(out: String): Long? {
            val words = SimControl.parcelWords(out) ?: return null
            if (words.size < 3 || words[0] != 0) return null
            return (words[1].toLong() and 0xFFFFFFFFL) or (words[2].toLong() shl 32)
        }

        /** Null when the reply to [SET] says Android accepted the choice; otherwise a short reason. */
        internal fun taken(out: String): String? {
            val words = SimControl.parcelWords(out) ?: return out.trim().lineSequence().firstOrNull()?.take(120).orEmpty().ifEmpty { "no answer" }
            return when {
                words.firstOrNull() != 0 -> SimControl.exceptionMessage(words) ?: "exception ${words.firstOrNull()}"
                words.getOrNull(1) == 0 -> "refused"
                else -> null
            }
        }

        /**
         * Runs [command] as the shell user via `su`, for the shell's permissions and package: MIUI's telephony looks up
         * the caller's packages and finds none for root. Falls back to root when `su` cannot switch user (no reply).
         */
        private fun asShell(command: String): String {
            val out = run("su", "2000", "-c", command)
            return if (SimControl.parcelWords(out) != null) out else run("su", "-c", command).ifEmpty { out }
        }

        private fun run(vararg words: String): String = runCatching {
            val process = ProcessBuilder(*words).redirectErrorStream(true).start()
            try {
                process.outputStream.close()
                if (!process.waitFor(WAIT_MS, TimeUnit.MILLISECONDS)) "" else process.inputStream.bufferedReader().readText()
            } finally {
                process.destroy()
            }
        }.getOrDefault("")
    }
}
