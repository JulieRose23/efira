package com.efira.app.modem

import android.content.Context
import android.location.Location
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import kotlin.math.abs

/**
 * The satellites' time against network time. A receiver solves its place and time from the same signals, so a fix whose
 * time is false is a false fix: half a minute off within the week puts every satellite a hundred kilometres away.
 */
object SkyClock {
    /**
     * A fix's time minus network time, [ms]. [exact]: against the time Android fetched from the network, else against
     * the phone's clock set automatically, which may still be wrong after a start without internet.
     */
    class Gap(val ms: Long, val exact: Boolean)

    /** The gap of [fix], from the receiver itself (the fused provider stamps the phone's own clock); null if there is nothing to compare with. */
    fun gap(context: Context, fix: Location): Gap? {
        val ageMs = (SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos) / 1_000_000
        val auto = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 0) == 1 }.getOrDefault(false)
        return gap(fix.time - (System.currentTimeMillis() - ageMs), networkNow()?.let { fix.time - (it - ageMs) }, auto)
    }

    /** [phoneMs] and [networkMs]: the fix's time minus the phone's clock and minus network time (null: not known). */
    internal fun gap(phoneMs: Long, networkMs: Long?, auto: Boolean): Gap? = when {
        // A driver that stamps fixes with the phone's own clock says nothing about the satellites.
        networkMs != null -> if (abs(networkMs) > OFF_MS && abs(phoneMs) <= OFF_MS) null else Gap(networkMs, exact = true)
        auto -> Gap(phoneMs, exact = false)
        else -> null
    }

    /** Network time by Android (13+), null until it was fetched. */
    private fun networkNow(): Long? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) runCatching { SystemClock.currentNetworkTimeClock().millis() }.getOrNull() else null

    /**
     * True if the satellites' time is false. True signals can still be dated wrong by whole weeks (the week number
     * rolls over, or stays wrong after a spoof), by up to 18 leap seconds, and by faulty drivers by days or time
     * zones: a gap close to whole quarters of an hour is none.
     */
    fun off(gapMs: Long): Boolean = abs(gapMs) > OFF_MS && Math.floorMod(gapMs + ROUND_MS, QUARTER_MS) > 2 * ROUND_MS

    /** True if the receiver tells the right time. */
    fun right(gapMs: Long): Boolean = abs(gapMs) <= OFF_MS

    private const val OFF_MS = 30_000L
    private const val ROUND_MS = 20_000L
    private const val QUARTER_MS = 900_000L
}
