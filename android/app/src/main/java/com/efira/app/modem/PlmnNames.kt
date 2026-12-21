package com.efira.app.modem

import android.content.Context
import java.util.Locale

/**
 * Country and network names by MCC and MNC, from `assets/plmn.tsv` (built by tools/plmn_list.py). About 41 KB, read
 * once; [of] blocks while reading, so call it off the main thread.
 */
class PlmnNames private constructor(private val countries: Map<String, String>, private val networks: Map<String, String>) {
    /** Lower-case ISO 3166 code; null for an unknown MCC. */
    fun country(mcc: String): String? = countries[mcc]

    /** Network name, or null if unknown. [mnc] as the SIM gives it: 2 or 3 digits. */
    fun network(mcc: String, mnc: String): String? = networks[mcc + mnc]

    /** "Germany · Telekom", or just the country for an unknown network; for an unknown MCC, the network name if any. */
    fun describe(mcc: String, mnc: String): String? {
        val iso = country(mcc) ?: return network(mcc, mnc)
        return listOfNotNull(countryName(iso), network(mcc, mnc)).joinToString(" · ")
    }

    companion object {
        @Volatile
        private var loaded: PlmnNames? = null

        /** The table if already loaded, else null. */
        val ready: PlmnNames? get() = loaded

        /** Loads the table once. An unreadable asset gives an empty table: names are omitted, not an error. */
        fun of(context: Context): PlmnNames = loaded ?: synchronized(this) {
            loaded ?: read(context).also { loaded = it }
        }

        private fun read(context: Context): PlmnNames =
            runCatching { context.assets.open("plmn.tsv").bufferedReader().useLines(::parse) }.getOrElse { parse(emptySequence()) }

        internal fun parse(lines: Sequence<String>): PlmnNames {
            val countries = HashMap<String, String>(256)
            val networks = HashMap<String, String>(4096)
            for (line in lines) {
                if (line.startsWith('#')) continue
                val tab = line.indexOf('\t').takeIf { it > 0 } ?: continue
                val code = line.substring(0, tab)
                if (code.length == 3) countries[code] = line.substring(tab + 1) else networks[code] = line.substring(tab + 1)
            }
            return PlmnNames(countries, networks)
        }

        fun countryName(iso: String): String =
            runCatching { Locale.Builder().setRegion(iso).build().getDisplayCountry(Locale.ENGLISH) }.getOrNull()?.ifEmpty { null } ?: iso.uppercase()
    }
}
