package com.efira.app.modem.shizuku

import android.content.SharedPreferences
import com.efira.app.modem.Rat
import org.json.JSONArray
import org.json.JSONObject

/** A lock on one RAT of a SIM: bands or a channel. [bands] are band numbers, or 850 / 900 / 1800 / 1900 for GSM. */
internal data class Kept(
    val rat: Rat,
    val bands: List<Int>,
    val channels: List<Int>,
    /**
     * True for a channel lock ([bands] then name the channel's band). A band lock's [channels] are those in sight on
     * its bands, for radios that take no bands without them.
     */
    val pinned: Boolean,
)

/**
 * All locks on a SIM's radio. Each request replaces the last, so it carries all of them; most radios don't report what
 * they hold, so the last request sent counts as locked.
 */
internal class KeptSearches(val all: List<Kept>) {
    val pins: List<Kept> get() = all.filter { it.pinned }
    val bandLocks: List<Kept> get() = all.filter { !it.pinned }

    /** The request to send. A RAT's band lock is suspended while one of its channels is locked. */
    fun request(): List<Search> = all.filter { kept -> kept.pinned || pins.none { it.rat == kept.rat } }
        .map { Search(it.rat, if (it.rat == Rat.GSM) GsmBands.numbers(it.bands) else it.bands, it.channels) }

    /** Locked bands of [rat], or null. */
    fun bands(rat: Rat): List<Int>? = bandLocks.lastOrNull { it.rat == rat }?.bands?.takeIf { it.isNotEmpty() }

    /** Locked channels of [rat], or null. */
    fun channels(rat: Rat): List<Int>? = pins.lastOrNull { it.rat == rat }?.channels?.takeIf { it.isNotEmpty() }

    fun text(): String = JSONArray(
        all.map { JSONObject().put("rat", it.rat.name).put("bands", JSONArray(it.bands)).put("channels", JSONArray(it.channels)).put("pinned", it.pinned) },
    ).toString()

    override fun equals(other: Any?): Boolean = other is KeptSearches && other.all == all

    override fun hashCode(): Int = all.hashCode()

    override fun toString(): String = text()

    companion object {
        val NONE = KeptSearches(emptyList())

        /** Parses [text]; [NONE] for anything else. */
        fun of(text: String): KeptSearches = runCatching {
            val list = JSONArray(text)
            KeptSearches(
                (0 until list.length()).mapNotNull { index ->
                    val item = list.getJSONObject(index)
                    val rat = Rat.entries.firstOrNull { it.name == item.optString("rat") } ?: return@mapNotNull null
                    Kept(rat, numbers(item.optJSONArray("bands")), numbers(item.optJSONArray("channels")), item.optBoolean("pinned"))
                },
            )
        }.getOrDefault(NONE)

        /**
         * Locks a reporting radio holds that were set elsewhere: channels only, since bands alone look like no lock (an
         * unlocked Samsung radio lists the first eight bands of every RAT).
         */
        fun reported(searches: List<Search>): KeptSearches = KeptSearches(
            searches.filter { it.channels.isNotEmpty() }.map { Kept(it.rat, if (it.rat == Rat.GSM) GsmBands.names(it.bands) else it.bands, it.channels, pinned = true) },
        )

        /** Parses the older format (the radio interface's own entries); null for anything else. */
        fun ofEarlier(text: String): KeptSearches? = runCatching {
            val list = JSONArray(text)
            KeptSearches(
                (0 until list.length()).mapNotNull { index ->
                    val item = list.getJSONObject(index)
                    val rat = when (item.optInt("ran")) {
                        1 -> Rat.GSM
                        2 -> Rat.WCDMA
                        3 -> Rat.LTE
                        6 -> Rat.NR
                        else -> return@mapNotNull null
                    }
                    val bands = numbers(item.optJSONArray("bands"))
                    val channels = numbers(item.optJSONArray("channels"))
                    Kept(rat, if (rat == Rat.GSM) GsmBands.names(bands) else bands, channels, pinned = !item.optBoolean("bandLock") && channels.isNotEmpty())
                },
            )
        }.getOrNull()

        private fun numbers(list: JSONArray?): List<Int> = if (list == null) emptyList() else (0 until list.length()).map(list::getInt)
    }
}

/** Non-root forcing state kept between runs, by key. */
internal interface Memory {
    operator fun get(key: String): String?

    /** Null forgets the key. */
    operator fun set(key: String, value: String?)

    fun keys(): Set<String>
}

internal class PreferencesMemory(private val preferences: SharedPreferences) : Memory {
    override fun get(key: String): String? = runCatching { preferences.getString(key, null) }.getOrNull()

    override fun set(key: String, value: String?) {
        preferences.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }

    override fun keys(): Set<String> = preferences.all.keys

    /** Migrates, once, the locks and learnt radio facts that older versions kept in [earlier]. */
    fun adopt(earlier: SharedPreferences) {
        if (preferences.getBoolean(ADOPTED, false)) return
        val edit = preferences.edit().putBoolean(ADOPTED, true)
        for ((key, value) in earlier.all) {
            val rest = key.substringAfter('.', "")
            when {
                key.startsWith("halSpecs.") && value is String -> KeptSearches.ofEarlier(value)?.let { edit.putString("$SEARCHES.$rest", it.text()) }
                key.startsWith("halChannels.") && value == true -> edit.putString("$WANTS_CHANNELS.$rest", "1")
                key.startsWith("halFirstFillAttempt.") && value is Int -> edit.putString("$FIRST_LIST.$rest", value.toString())
            }
        }
        edit.apply()
    }

    companion object {
        private const val ADOPTED = "earlierAdopted"

        /** A SIM's [KeptSearches]: "searches.sim1". */
        const val SEARCHES = "searches"

        /** Per SIM: the boot count at which [SEARCHES] was last sent. */
        const val BOOT = "boot"

        // Learnt facts about a phone's radio, keyed by "<maker>.<model>":
        /** It takes a band lock only with the channels in sight named. */
        const val WANTS_CHANNELS = "wantsChannels"

        /** It holds an LTE or NR band lock with no channels named. */
        const val BANDS_ALONE = "bandsAlone"

        /**
         * It switches off RATs a request leaves out, so every request names them all. A GSM or UMTS lock is no sign of
         * it: the two share one mask, and a list with one takes the other off on any Qualcomm radio.
         */
        const val NAMES_EVERY_NETWORK = "switchesOffUnnamed"

        /** The first "every band" list it accepts ("….lte", "….nr", "….lte+nr"). */
        const val FIRST_LIST = "firstList"

        /** After "anything" it reported GSM without 1800. */
        const val UNSEEN_1800 = "unseen1800"

        /** "Anything" turned GSM 1800 back on. */
        const val RESTORES_1800 = "restores1800"

        /** Its MediaTek radio took a band lock and didn't follow it; the value is the firmware it was seen on. */
        const val IGNORES_LOCKS = "ignoresLocks"

        /** Per RAT ("….gsm"): it said yes to channels of 2G or 3G and didn't hold them; the value is the firmware. */
        const val IGNORES_OLDER = "ignoresOlder"
    }
}
