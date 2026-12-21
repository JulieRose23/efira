package com.efira.app.core

import android.content.Context
import com.efira.app.modem.PlmnNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What each network is called and how its sites are drawn, by `assets/network_looks.tsv`: the operators of one country
 * differ in colour and shape. A network the table does not have takes a colour and a shape its country's operators leave
 * free, by its name, so that it is the same in every file.
 */
class NetworkLooks internal constructor(private val names: PlmnNames, lines: Sequence<String>) {
    /** A network's name, null if neither the file nor the table has one, and its look. */
    class Named(val title: String?, val look: SiteLook)

    private class Operator(val title: String, val look: SiteLook, names: List<String>) {
        private val names = names.map(::plain)

        /** [name] is [plain]. */
        fun has(name: String): Boolean = names.any { name == it || name.startsWith("$it ") }
    }

    private val countries: Map<String, List<Operator>> = lines.filter { it.isNotEmpty() && !it.startsWith('#') }.map { it.split('\t') }
        .groupBy({ it[0] }) { row ->
            val color = SiteColor.entries.first { it.key == row[2] }
            val shape = SiteShape.ofKey(row[3])!!
            Operator(row[1], SiteLook(color.rgb, shape), row.getOrNull(4)?.split('|') ?: listOf(row[1]))
        }

    /** [operator] is the file's own name for the network: its title then. [mcc] is −1 for a file without codes. */
    fun of(mcc: Int, mnc: Int, operator: String?): Named {
        val code = if (mcc in 0..999 && mnc in 0..999) "%03d".format(mcc) else null
        val country = code?.let(names::country)
        val official = code?.let { names.network(it, "%02d".format(mnc)) ?: names.network(it, "%03d".format(mnc)) }
        val here = countries[country].orEmpty()
        // A name without a code may be any country's: the first that has it, as a brand looks alike in most.
        val known = official?.let(::plain)?.let { name -> here.firstOrNull { it.has(name) } }
            ?: operator?.let(::plain)?.let { name -> if (code != null) here.firstOrNull { it.has(name) } else countries.values.firstNotNullOfOrNull { all -> all.firstOrNull { it.has(name) } } }
        val title = operator ?: known?.title ?: official
        val look = known?.look ?: (official ?: operator ?: code?.let { "$it-$mnc" })?.let { spare(here, plain(it)) } ?: SiteLook.UNKNOWN
        return Named(title, look)
    }

    private fun spare(taken: List<Operator>, name: String): SiteLook {
        val colors = SiteColor.entries.filter { color -> color != SiteColor.GREY && taken.none { it.look.rgb == color.rgb } }.ifEmpty { SiteColor.entries }
        val shapes = SiteShape.entries.filter { shape -> taken.none { it.look.shape == shape } }.ifEmpty { SiteShape.entries }
        val hash = name.hashCode()
        return SiteLook(colors[Math.floorMod(hash, colors.size)].rgb, shapes[Math.floorMod(hash / 31, shapes.size)])
    }

    companion object {
        @Volatile
        private var loaded: NetworkLooks? = null

        /** Null until [load]: networks have no name or look yet. */
        val ready: NetworkLooks? get() = loaded

        /** Reads the tables once. Blocks: call off the main thread, before any cell file is parsed. */
        fun load(context: Context) {
            if (loaded != null) return
            val names = PlmnNames.of(context)
            synchronized(this) {
                if (loaded == null) loaded = context.assets.open("network_looks.tsv").bufferedReader().useLines { NetworkLooks(names, it) }
            }
        }

        internal fun use(looks: NetworkLooks?) {
            loaded = looks
        }

        private val picked = MutableStateFlow<Map<String, SiteLook>>(emptyMap())

        /** The looks chosen in the app in place of the table's, by [SiteNetwork.key]; CellFiles keeps them. */
        val chosen: StateFlow<Map<String, SiteLook>> = picked

        internal fun choose(looks: Map<String, SiteLook>) {
            picked.value = looks
        }

        /** [chosen] as text: a line for each with the key, the colour and the shape. */
        fun write(looks: Map<String, SiteLook>): String = looks.entries.joinToString("\n") { (key, look) -> "$key\t${look.hex}\t${look.shape.key}" }

        /** What [write] wrote; lines that are none of its are left out. */
        fun read(text: String?): Map<String, SiteLook> = buildMap {
            for (line in text.orEmpty().lines()) {
                val (key, hex, name) = line.split('\t').takeIf { it.size == 3 } ?: continue
                val rgb = hex.removePrefix("#").takeIf { it.length == 6 }?.toIntOrNull(16) ?: continue
                put(key, SiteLook(rgb, SiteShape.ofKey(name) ?: continue))
            }
        }

        /** Names are compared by their letters, digits and «&», «+», «!», «:», «)» (1&1, life:), m:tel), in one case. */
        internal fun plain(name: String): String {
            val out = StringBuilder(name.length)
            for (char in name.lowercase()) {
                if (char.isLetterOrDigit() || char in "&+!:)") out.append(char) else if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
            }
            return out.trim().toString()
        }
    }
}
