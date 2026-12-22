package com.efira.app.ui.modem

import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SourceKind

/**
 * Modem pages; [key] is persisted in saved orders and must never change. [NR_DOWN]: the NR leg's downlink beside LTE; on SA
 * NR's is [CA_DOWN].
 */
internal enum class ModemPage(val key: String) {
    GRAPH("graph"), RACH("rach"), SESSIONS("sessions"), MIMO("mimo"), CA_UP("ca-ul"), SPATIAL("spatial"), CA_DOWN("ca-dl"),
    LTE_UP("lte-ul"), NR_DOWN("dual"), CELLS("cells"), CARRIERS("carriers"), GNSS("gnss"), CONFIG("config"), DATA("data"), DEDICATED("dedicated"),
    SIGNALLING("signalling"), EVENTS("events"),
}

/** One page set per radio mode, each with its own order; [PLAIN] is used without root. */
internal enum class PageSet(val key: String, val label: String) {
    NSA("nr-nsa", "NR-NSA"), SA("nr-sa", "NR-SA"), LTE("lte", "LTE"), UMTS("wcdma", "WCDMA"),
    EVDO("evdo", "1xEV"), CDMA("cdma", "CDMA"), GSM("gsm", "GSM"),
    PLAIN("plain", "");

    companion object {
        val MODES = listOf(NSA, SA, LTE, UMTS, EVDO, CDMA, GSM)

        /** Sets of technologies hardly any network still runs: offered for ordering only once met ([pillShown]). */
        val DORMANT = setOf(EVDO, CDMA)
    }
}

/**
 * Whether the page-order sheet offers [mode]: always, unless it is [PageSet.DORMANT]; then only while it is the set on
 * screen ([onScreen]), the one picked in the sheet ([picked]) or one with a saved order of its own.
 */
internal fun pillShown(mode: PageSet, onScreen: PageSet, picked: PageSet?, orders: PageOrders): Boolean =
    mode !in PageSet.DORMANT || mode == onScreen || mode == picked || orders.of(mode) != null

/** Returns the page set for the SIM's mode; always [PageSet.PLAIN] without root, unless [l1]. */
internal fun pageSetOf(source: SourceKind?, sim: ResolvedSim, l1: Boolean = false): PageSet {
    if (source?.rooted != true && !l1) return PageSet.PLAIN
    val rat = sim.primary?.cell?.rat
    return when {
        sa(sim) -> PageSet.SA
        nsa(sim) -> PageSet.NSA
        rat == Rat.LTE || rat == null -> PageSet.LTE
        rat == Rat.GSM -> PageSet.GSM
        rat == Rat.CDMA -> PageSet.CDMA
        rat == Rat.EVDO -> PageSet.EVDO
        else -> PageSet.UMTS
    }
}

/** Returns the default pages and order for [set]. Pages fed by modem diagnostics need root (or [l1]). */
internal fun defaultPages(source: SourceKind?, set: PageSet, l1: Boolean = false): List<ModemPage> {
    val rooted = source?.rooted == true
    // Carrier figures without root ([l1]) come without signalling or Dedicated Mode data, and without random accesses:
    // their page holds the call alone, while one is up ([ShownRows.missing]). Without root, sessions and data metrics
    // come from Android's APIs (more via Shizuku).
    if (!rooted && l1) return defaultPages(SourceKind.MEDIATEK, set) - setOf(ModemPage.SIGNALLING, ModemPage.DEDICATED)
    if (!rooted) {
        val linked = source == SourceKind.SHIZUKU || source == SourceKind.ANDROID
        return listOfNotNull(
            ModemPage.SESSIONS.takeIf { linked }, ModemPage.GRAPH, ModemPage.CELLS, ModemPage.GNSS, ModemPage.CONFIG, ModemPage.DATA.takeIf { linked }, ModemPage.EVENTS,
        ) - HIDDEN_PAGES
    }
    val all = when (set) {
        PageSet.SA -> listOf(
            ModemPage.GRAPH, ModemPage.RACH, ModemPage.SESSIONS, ModemPage.DEDICATED, ModemPage.CA_UP, ModemPage.CA_DOWN,
            ModemPage.CELLS, ModemPage.GNSS, ModemPage.DATA, ModemPage.CONFIG, ModemPage.SIGNALLING, ModemPage.EVENTS,
        )
        PageSet.NSA -> listOf(
            ModemPage.GRAPH, ModemPage.RACH, ModemPage.SESSIONS, ModemPage.DEDICATED, ModemPage.CA_DOWN, ModemPage.LTE_UP, ModemPage.CA_UP, ModemPage.NR_DOWN,
            ModemPage.CELLS, ModemPage.CARRIERS, ModemPage.GNSS, ModemPage.DATA, ModemPage.CONFIG, ModemPage.SIGNALLING, ModemPage.EVENTS,
        )
        PageSet.LTE, PageSet.PLAIN -> listOf(
            ModemPage.GRAPH, ModemPage.RACH, ModemPage.SESSIONS, ModemPage.MIMO, ModemPage.CA_UP, ModemPage.SPATIAL, ModemPage.CA_DOWN,
            ModemPage.CELLS, ModemPage.CARRIERS, ModemPage.GNSS, ModemPage.DATA, ModemPage.CONFIG, ModemPage.DEDICATED, ModemPage.SIGNALLING, ModemPage.EVENTS,
        )
        PageSet.GSM -> listOf(
            ModemPage.GRAPH, ModemPage.SESSIONS, ModemPage.DATA, ModemPage.RACH, ModemPage.CELLS, ModemPage.CONFIG, ModemPage.DEDICATED,
            ModemPage.SIGNALLING, ModemPage.EVENTS,
        )
        // WCDMA Data Metrics covers HSDPA / DC-HSDPA, HSUPA / EUL and RLC AM.
        PageSet.UMTS -> listOf(
            ModemPage.GRAPH, ModemPage.SESSIONS, ModemPage.RACH, ModemPage.DATA, ModemPage.CELLS, ModemPage.DEDICATED, ModemPage.GNSS,
            ModemPage.CONFIG, ModemPage.SIGNALLING, ModemPage.EVENTS,
        )
        PageSet.EVDO, PageSet.CDMA -> listOf(
            ModemPage.GRAPH, ModemPage.DATA, ModemPage.CELLS, ModemPage.DEDICATED, ModemPage.CONFIG, ModemPage.SIGNALLING, ModemPage.EVENTS,
        )
    }
    // No per-modem filter: Site Carriers comes from LTE signalling, and Shannon also logs RACH attempts (0x55, 0x17),
    // calls and LTE DL modulation.
    return all - HIDDEN_PAGES
}

/** Pages kept in the code but left out of the pager. */
private val HIDDEN_PAGES = setOf(ModemPage.CARRIERS, ModemPage.GNSS)

/** Pages that need no serving cell: all the pager shows while there is none and none kept. */
internal val UNSERVED_PAGES = setOf(ModemPage.CELLS, ModemPage.SIGNALLING, ModemPage.EVENTS)

/** Returns the pages for the SIM's mode, in the saved order for that mode or the default; none of [without]. */
internal fun pagesFor(source: SourceKind?, sim: ResolvedSim, l1: Boolean, orders: PageOrders, without: Set<ModemPage> = emptySet()): List<ModemPage> {
    val set = pageSetOf(source, sim, l1)
    return ordered(defaultPages(source, set, l1) - without, orders.of(set))
}

/**
 * What [page] of [set] shows, whichever set it is in: a matrix of a direction and a technology has a page of its own only
 * beside the other technology. Different for each page of a set.
 */
internal fun contentOf(page: ModemPage, set: PageSet): ModemPage = when {
    set == PageSet.SA && page == ModemPage.CA_DOWN -> ModemPage.NR_DOWN
    set == PageSet.LTE && page == ModemPage.CA_UP -> ModemPage.LTE_UP
    else -> page
}

/** The page among [pages] of [set] with [content]; without one, the other technology's matrix of the same direction. */
internal fun pageShowing(content: ModemPage, pages: List<ModemPage>, set: PageSet): ModemPage? {
    val other = when (content) {
        ModemPage.NR_DOWN -> ModemPage.CA_DOWN
        ModemPage.CA_DOWN -> ModemPage.NR_DOWN
        ModemPage.CA_UP -> ModemPage.LTE_UP
        ModemPage.LTE_UP -> ModemPage.CA_UP
        else -> null
    }
    return pages.firstOrNull { contentOf(it, set) == content } ?: other?.let { pages.firstOrNull { page -> contentOf(page, set) == it } }
}

/**
 * Returns [default] arranged by [saved]. Pages missing from [saved] (new or unhidden ones) go after the page they
 * follow by default; pages in [saved] but not in [default] are dropped.
 */
internal fun ordered(default: List<ModemPage>, saved: List<ModemPage>?): List<ModemPage> {
    if (saved.isNullOrEmpty()) return default
    val result = saved.filter { it in default }.distinct().toMutableList()
    for ((index, page) in default.withIndex()) {
        if (page in result) continue
        val before = default.subList(0, index).lastOrNull { it in result }
        result.add(if (before == null) 0 else result.indexOf(before) + 1, page)
    }
    return result
}

/** The saved page order per set; a set without one uses the default. Stored as `lte=graph,cells,…;nr-nsa=…`. */
internal class PageOrders private constructor(private val orders: Map<PageSet, List<ModemPage>>) {
    fun of(set: PageSet): List<ModemPage>? = orders[set]

    /** Returns a copy with [order] for [set]. A null order or the set's [default] clears it, so the default applies. */
    fun with(set: PageSet, order: List<ModemPage>?, default: List<ModemPage>): PageOrders =
        PageOrders(if (order == null || order == default) orders - set else orders + (set to order))

    fun encode(): String = orders.entries.joinToString(";") { (set, pages) -> "${set.key}=${pages.joinToString(",") { it.key }}" }

    override fun equals(other: Any?): Boolean = other is PageOrders && other.orders == orders

    override fun hashCode(): Int = orders.hashCode()

    companion object {
        val NONE = PageOrders(emptyMap())

        fun parse(text: String): PageOrders {
            if (text.isBlank()) return NONE
            val orders = text.split(';').mapNotNull { part ->
                val set = PageSet.entries.firstOrNull { it.key == part.substringBefore('=') } ?: return@mapNotNull null
                val pages = part.substringAfter('=', "").split(',').mapNotNull { key -> ModemPage.entries.firstOrNull { it.key == key } }.distinct()
                if (pages.isEmpty()) null else set to pages
            }.toMap()
            return PageOrders(orders)
        }
    }
}

internal fun pageTitle(page: ModemPage, set: PageSet, source: SourceKind?): String {
    val plain = set == PageSet.PLAIN
    // Without root (MediaTek L1 included), sessions and traffic come from Android and carry no mode.
    val android = source == SourceKind.ANDROID || source == SourceKind.SHIZUKU
    val mode = when (set) {
        PageSet.NSA -> "NSA"
        PageSet.SA -> "SA"
        PageSet.GSM -> "GSM"
        PageSet.UMTS -> "WCDMA"
        PageSet.EVDO -> "1xEV"
        PageSet.CDMA -> "CDMA"
        else -> "LTE"
    }
    return when (page) {
        ModemPage.GRAPH -> if (plain) "Cell Graphing" else "$mode Cell Graphing"
        // Without root it holds the call alone.
        ModemPage.RACH -> if (android) (if (set == PageSet.SA) "VoNR Analysis" else "VxLTE Analysis") else when (set) {
            PageSet.SA -> "SA Access Channel"
            PageSet.NSA -> "NSA Access Channel"
            PageSet.GSM -> "GSM RACH Analysis"
            PageSet.UMTS -> "WCDMA RACH Analysis"
            else -> "LTE RACH Analysis"
        }
        ModemPage.SESSIONS -> when {
            android -> "Sessions"
            set == PageSet.SA -> "SA Sessions"
            set == PageSet.GSM -> "GPRS Data PDP Context"
            set == PageSet.UMTS -> "WCDMA UTRA Sessions"
            else -> "EUTRA Sessions"
        }
        ModemPage.MIMO -> "LTE MIMO"
        ModemPage.CA_UP -> "$mode CA Matrix UL"
        ModemPage.SPATIAL -> "LTE MIMO Spatial"
        ModemPage.CA_DOWN -> when (set) {
            PageSet.NSA -> "EUTRA CA Matrix"
            PageSet.SA -> "SA CA Matrix DL"
            else -> "LTE CA Matrix DL"
        }
        ModemPage.LTE_UP -> "LTE CA Matrix UL"
        ModemPage.NR_DOWN -> "NSA CA Matrix DL"
        ModemPage.CELLS -> "Cell Table"
        ModemPage.CARRIERS -> "Site Carriers"
        ModemPage.GNSS -> "GNSS"
        ModemPage.CONFIG -> when {
            set == PageSet.GSM -> "GSM Cell Config"
            plain -> "Cell Configurations"
            else -> "$mode Cell Configurations"
        }
        ModemPage.DATA -> when {
            android && plain -> "Data Metrics"
            set == PageSet.GSM -> "GPRS Data Metrics"
            set == PageSet.CDMA -> "1xRTT Data"
            set == PageSet.EVDO -> "1xEV Data"
            else -> "$mode Data Metrics"
        }
        ModemPage.DEDICATED -> "$mode Dedicated Mode"
        ModemPage.SIGNALLING -> "Signaling"
        ModemPage.EVENTS -> "Events"
    }
}
