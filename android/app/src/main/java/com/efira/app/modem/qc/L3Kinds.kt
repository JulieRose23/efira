package com.efira.app.modem.qc

import com.efira.app.modem.SearchWords

/** Signalling filter groups; only protocols the app decodes. */
enum class L3Group(val title: String) {
    NAS("NAS"), GERAN("RRC GERAN"), UMTS("RRC UMTS"), CDMA("CDMA / 1xEV"),
    LTE_RRC("RRC EUTRA"), NR_RRC("RRC NR"), IMS("IMS"),
    POSITIONING("LPP / ULP"), PC5("PC5 / V2X"),
}

/**
 * A message kind in the signalling filter: group, then protocol (NAS), channel (RRC; [L3Kinds.PDU] for a configuration
 * piece logged on its own) or nothing (IMS), then name.
 */
data class L3Kind(val group: L3Group, val sub: String, val name: String) {
    val id: String get() = "${group.name}|$sub|$name"
}

/** A filter protocol or channel with its kinds; [title] is empty for IMS, whose methods sit under the group. */
class L3FilterSub(val group: L3Group, val title: String, val kinds: List<L3Kind>) {
    val wildcard: String get() = "${group.name}|$title|*"
}

class L3FilterGroup(val group: L3Group, val subs: List<L3FilterSub>) {
    val kinds: List<L3Kind> get() = subs.flatMap { it.kinds }
    val wildcard: String get() = "${group.name}|*"
}

/** Tri-state of a filter node: all shown, none, or some. */
enum class Tick { ON, OFF, SOME }

object L3Kinds {
    const val PDU = "PDU"

    fun of(message: L3Message): L3Kind = when (message.layer) {
        L3Layer.LTE_EMM, L3Layer.LTE_ESM, L3Layer.NR_MM, L3Layer.NR_SM, L3Layer.GMM, L3Layer.GSM_SM, L3Layer.GSM_MM, L3Layer.GSM_CC,
        L3Layer.SMS, L3Layer.SS ->
            L3Kind(L3Group.NAS, message.layer.label, message.name)
        L3Layer.UMTS_RRC -> L3Kind(L3Group.UMTS, message.channel ?: "RRC", message.name)
        L3Layer.CDMA_1X, L3Layer.EVDO -> L3Kind(L3Group.CDMA, message.channel ?: message.layer.label, message.name)
        // GERAN is split by protocol, not channel: RR (with broadcast) and RLC/MAC.
        L3Layer.GSM_RR, L3Layer.GSM_RMAC -> L3Kind(L3Group.GERAN, message.layer.label, message.name)
        L3Layer.LTE_RRC -> L3Kind(L3Group.LTE_RRC, message.channel ?: "RRC", message.name)
        L3Layer.NR_RRC -> L3Kind(L3Group.NR_RRC, message.channel ?: PDU, message.name)
        // Responses go under the method they answer (from CSeq).
        L3Layer.SIP -> L3Kind(L3Group.IMS, "", message.detail ?: message.name)
        L3Layer.LPP -> L3Kind(L3Group.POSITIONING, "LPP", message.name)
        L3Layer.ULP -> L3Kind(L3Group.POSITIONING, "ULP", message.name)
        L3Layer.PC5_RRC -> L3Kind(L3Group.PC5, message.channel ?: "PC5", message.name)
    }

    /**
     * Whether every one of [words] occurs in the message's protocol, channel, name, inner message (either also by its
     * [otherNames] or [written together][together]), detail, cell or hints ([facts]): "nr reconf" finds NR
     * reconfigurations, "release" releases of either RAT, "mib" the MIB of every RAT, "pci 245" what came from that cell
     * or names it.
     */
    fun matches(message: L3Message, words: List<String>, facts: String? = null): Boolean {
        if (words.isEmpty()) return true
        val text = listOfNotNull(
            message.layer.label, otherLabel(message.layer.label), message.channel, message.name, otherNames(message.name), message.inside, message.inside?.let(::otherNames),
            message.detail, SearchWords.cell(message.pci, message.arfcn, umts = message.layer == L3Layer.UMTS_RRC), facts,
        ).joinToString(" ").lowercase()
        return words.all { SearchWords.holds(text, it) || together(message.name, it) || message.inside?.let { inside -> together(inside, it) } == true }
    }

    /** 3GPP's name, lower case, of a protocol with another [label] ([L3Layer.label]); empty for the rest. */
    fun otherLabel(label: String): String = when (label) {
        L3Layer.NR_MM.label -> "5gmm"
        L3Layer.NR_SM.label -> "5gsm"
        else -> ""
    }

    /**
     * Short forms of the terms in message names, applied in this order: TR 21.905 (HO, LAU, RAU, SIB), TS 24.301 (ESR,
     * TAU), 24.501 (NSSAA), 38.300 (MIB, SMC), 38.331 (IDC, SI). The number joins the short form: "SIB1", GERAN's "SI2quater".
     */
    private val SHORT = listOf(
        "master information block" to "mib",
        "(?:system information block type|sysinfotype) (?=\\d)" to "sib",
        "system information type " to "si",
        "system information(?! block)" to "si",
        "tracking area update" to "tau",
        "routing area update" to "rau",
        "location updating" to "lau",
        "security mode command" to "smc",
        "extended service request" to "esr",
        "network slice-specific authentication" to "nssaa",
        "in-device coexistence" to "idc",
        "handover" to "ho",
        "downlink" to "dl",
        "uplink" to "ul",
    ).map { (full, short) -> Regex(full) to short }

    /** The reverse for the blocks the logs name in short: NR's and UMTS's "MIB", "SIB1", "SysInfoType 1". */
    private val FULL = listOf(
        "\\bmib\\b" to "master information block",
        "(?:\\bsib|sysinfotype )(?=\\d)" to "system information block type ",
    ).map { (short, full) -> Regex(short) to full }

    /** [otherNames] by name: a search asks for every message of the list, while the names are few. */
    private val others = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * What else a message [name] is searched by, lower case: with 3GPP's short forms for its terms and with full ones for
     * its short ones ("System Information Block Type 1-NB": "sib1-nb"; "MIB": "master information block"). Empty if neither.
     */
    fun otherNames(name: String): String = others.getOrPut(name) {
        val text = name.lowercase()
        listOf(SHORT, FULL).map { forms -> forms.fold(text) { now, (form, other) -> form.replace(now, other) } }.filter { it != text }.joinToString(" ")
    }

    /** [name] and its [otherNames] without spaces and hyphens from each of their words on, each after a bar. */
    private val joined = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Whether [word] begins a run of the words of a message [name] written together, as the specifications write them:
     * "rrcreconfiguration", "securitymode". From five letters on: a shorter one joins words by chance ("sms" in "SM Status").
     */
    private fun together(name: String, word: String): Boolean {
        if (' ' in word) return false
        val run = word.filter { it.isLetterOrDigit() }
        if (run.length < TOGETHER_MIN) return false
        val runs = joined.getOrPut(name) {
            listOf(name.lowercase(), otherNames(name)).joinToString("") { text ->
                val parts = text.split(' ').map { part -> part.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
                parts.indices.joinToString("") { "|" + parts.drop(it).joinToString("") }
            }
        }
        val at = runs.indexOf("|$run")
        return at >= 0 && (!run.last().isDigit() || generateSequence(at) { from -> runs.indexOf("|$run", from + 1).takeIf { it >= 0 } }
            .any { runs.getOrNull(it + run.length + 1)?.isDigit() != true })
    }

    private const val TOGETHER_MIN = 5

    /** Words of a search ([SearchWords.of]). */
    fun words(query: String): List<String> = SearchWords.of(query)

    /**
     * Kinds of [tree] with a word starting with each of [words] (lower case) in their group, protocol or channel and
     * name (its [otherNames] and written [together] too), in the tree's order: "ue ca" finds the UE capability messages of every RAT, "lte ue
     * ca" LTE's, "pcch" every paging. Word starts, unlike [matches], so that two letters already narrow it down: "ue"
     * skips "Request". The layer labels [matches] searches by count too ("lte", "sip").
     */
    fun find(tree: List<L3FilterGroup>, words: List<String>): List<L3Kind> {
        if (words.isEmpty()) return emptyList()
        return tree.flatMap { group ->
            val label = when (group.group) {
                L3Group.LTE_RRC -> L3Layer.LTE_RRC.label
                L3Group.IMS -> L3Layer.SIP.label
                L3Group.POSITIONING -> "lpp ulp supl"
                L3Group.PC5 -> "pc5 v2x sidelink"
                else -> ""
            }
            group.subs.flatMap { sub ->
                val where = "${group.group.title} $label ${sub.title} ${otherLabel(sub.title)} ".lowercase()
                sub.kinds.filter { kind ->
                    val text = where + kind.name.lowercase() + " " + otherNames(kind.name)
                    words.all { SearchWords.holds(text, it, start = true) || together(kind.name, it) }
                }
            }
        }
    }

    /**
     * Kinds listed before any message arrives: every message name the app uses, each group's protocols or channels in
     * the order below, names alphabetical (IMS: methods in the order below).
     */
    private val CATALOGUE: Map<L3Group, List<Pair<String, List<String>>>> = mapOf(
        L3Group.NAS to listOf(
            "MM5G" to L3.NR_MM.values + listOf("5GMM message", "5GMM message (protected)"),
            "SM5G" to L3.NR_SM.values + listOf("5GSM message", "5GSM message (protected)"),
            "CC" to L3.GSM_CC_TYPES.values + listOf("CC message"),
            "MM" to L3.GSM_MM_TYPES.values + listOf("MM message"),
            "GMM" to L3.GMM.values + listOf("GMM message"),
            "EMM" to L3.LTE_EMM.values + listOf("Service Request", "EMM message", "EMM message (protected)"),
            "ESM" to L3.LTE_ESM.values + listOf("ESM message", "ESM message (protected)"),
            "SMS" to L3.SMS_TYPES.values + listOf("SMS message"),
            "SM" to L3.GSM_SM_TYPES.values.distinct() + listOf("SM message"),
            "SS" to L3.SS_TYPES.values + listOf("SS message"),
        ),
        L3Group.UMTS to listOf(
            "DL-DCCH" to L3.UMTS_DL_DCCH,
            "UL-DCCH" to L3.UMTS_UL_DCCH + L3.UMTS_UL_DCCH_LATER,
            "DL-CCCH" to L3.UMTS_DL_CCCH,
            "UL-CCCH" to L3.UMTS_UL_CCCH + L3.UMTS_UL_CCCH_LATER,
            "PCCH" to listOf("Paging Type 1"),
            "BCCH-BCH" to L3.UMTS_BROADCAST,
            "BCCH-FACH" to L3.UMTS_BCCH_FACH,
        ),
        L3Group.CDMA to listOf(
            "R-ACH" to L3.CDMA_ACCESS_TYPES.values.toList(),
            "R-TC" to L3.CDMA_REV_TC_TYPES.values.toList(),
            "F-SYNC" to listOf("Sync Channel Message"),
            "F-PCH" to L3.CDMA_PAGING_TYPES.values.toList(),
            "F-TC" to L3.CDMA_FWD_TC_TYPES.values.toList(),
            "1xEV-CC" to listOf("Page", "ConnectionDeny", "TrafficChannelAssignment", "UATIAssignment", "ConnectionClose", "SessionClose"),
            "1xEV-CC-BC" to listOf("Sync", "QuickConfig", "SectorParameters", "AccessParameters", "BroadcastOverhead"),
            "1xEV-AC" to listOf("ConnectionRequest", "RouteUpdate", "UATIRequest", "HardwareIDResponse"),
            "1xEV-FTC" to listOf("TrafficChannelAssignment", "ConnectionClose", "SessionClose", "ConfigurationRequest", "AttributeUpdateRequest"),
            "1xEV-RTC" to listOf("RouteUpdate", "TrafficChannelComplete", "ConnectionClose", "SessionClose", "ConfigurationResponse"),
        ),
        L3Group.GERAN to listOf(
            "RR" to L3.GSM_RR.values + listOf(L3.CHANNEL_REQUEST, L3.PACKET_CHANNEL_REQUEST),
            "RMAC" to L3.GPRS_DL.values + L3.GPRS_UL.values + listOf("Unknown DL RLC/MAC Message", "Unknown UL RLC/MAC Message"),
        ),
        L3Group.LTE_RRC to listOf(
            "BCCH-BCH" to listOf("Master Information Block"),
            "BCCH-DL-SCH" to listOf("System Information Block Type 1", "System Information"),
            "BCCH-DL-SCH-BR" to L3.LTE_BR,
            "MCCH" to L3.LTE_MCCH,
            "PCCH" to listOf("Paging"),
            "DL-CCCH" to L3.LTE_DL_CCCH,
            "DL-DCCH" to L3.LTE_DL_DCCH,
            "UL-CCCH" to L3.LTE_UL_CCCH + L3.LTE_UL_CCCH_LATER,
            "UL-DCCH" to L3.LTE_UL_DCCH + L3.LTE_UL_DCCH_LATER,
            "BCCH-BCH-NB" to listOf("Master Information Block-NB"),
            "BCCH-DL-SCH-NB" to listOf("System Information Block Type 1-NB", "System Information-NB"),
            "PCCH-NB" to listOf("Paging-NB"),
            "SC-MCCH-NB" to listOf("SCPTM Configuration-NB"),
            "DL-CCCH-NB" to L3.LTE_NB_DL_CCCH,
            "DL-DCCH-NB" to L3.LTE_NB_DL_DCCH,
            "UL-CCCH-NB" to L3.LTE_NB_UL_CCCH,
            "UL-DCCH-NB" to L3.LTE_NB_UL_DCCH,
        ),
        L3Group.NR_RRC to listOf(
            "BCCH-BCH" to listOf("MIB"),
            // Qualcomm logs the SIBs after SIB1 on their own, split out of the System Information.
            "BCCH-DL-SCH" to listOf("SIB1", "System Information") + (2..9).map { "SIB$it" },
            "PCCH" to listOf("Paging"),
            "DL-CCCH" to L3.NR_DL_CCCH,
            "DL-DCCH" to L3.NR_DL_DCCH,
            "UL-CCCH" to L3.NR_UL_CCCH,
            "UL-CCCH1" to listOf(L3.NR_UL_CCCH1),
            "UL-DCCH" to L3.NR_UL_DCCH + L3.NR_UL_DCCH_LATER,
            PDU to L3.NR_PIECES.values.map { it.title },
        ),
        L3Group.IMS to listOf(
            "" to listOf("REGISTER", "INVITE", "PRACK", "CANCEL", "ACK", "BYE", "SUBSCRIBE", "NOTIFY", "UPDATE", "REFER", "MESSAGE", "INFO", "PUBLISH", "OPTIONS"),
        ),
        L3Group.POSITIONING to listOf(
            "LPP" to L3.LPP_MESSAGES + listOf("LPP Acknowledgement"),
            "ULP" to L3.ULP_ROOT_MESSAGES + L3.ULP_EXT_MESSAGES,
        ),
        L3Group.PC5 to listOf(
            "SBCCH-SL-BCH" to listOf("Master Information Block-SL"),
            "SBCCH-SL-BCH-V2X" to listOf("Master Information Block-SL-V2X"),
            "SBCCH-SL-BCH-NR" to listOf("MIB Sidelink"),
            "SCCH-NR" to L3.NR_SCCH_C1 + L3.NR_SCCH_C2,
        ),
    )

    /**
     * The filter tree: the catalogue plus any [seen] kinds missing from it (sorted in; new channels last). CDMA / 1xEV
     * only once [seen] has a message of it: hardly any network still runs it.
     */
    fun tree(seen: Collection<L3Kind>): List<L3FilterGroup> = L3Group.entries.filter { group ->
        group != L3Group.CDMA || seen.any { it.group == group }
    }.map { group ->
        val known = CATALOGUE[group].orEmpty()
        val extra = seen.filter { it.group == group }.groupBy { it.sub }
        val subs = known.map { it.first } + extra.keys.filter { sub -> known.none { it.first == sub } }
        L3FilterGroup(group, subs.map { sub ->
            val names = known.firstOrNull { it.first == sub }?.second.orEmpty()
            val more = extra[sub].orEmpty().map { it.name }.filter { it !in names }.distinct()
            // IMS keeps the method order with extras after it; elsewhere all alphabetical.
            val all = if (group == L3Group.IMS) names + more.sorted() else (names + more).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
            L3FilterSub(group, sub, all.map { L3Kind(group, sub, it) })
        })
    }
}

/**
 * Hidden signalling kinds: kind ids, plus "group|channel|*" / "group|*" for a whole protocol, channel or group, so a
 * kind first seen later stays hidden with it.
 */
class L3Filter(val hidden: Set<String>) {
    val active: Boolean get() = hidden.isNotEmpty()

    /** Whether the kinds of [tree] shown are exactly [kinds]. */
    fun showsOnly(tree: List<L3FilterGroup>, kinds: Collection<L3Kind>): Boolean {
        val wanted = kinds.toHashSet()
        return tree.all { group -> group.kinds.all { (it in wanted) != hides(it) } }
    }

    /** [kinds] shown, the rest as it was; [tree] holds their groups and channels. */
    fun showing(tree: List<L3FilterGroup>, kinds: Collection<L3Kind>): L3Filter = kinds.fold(this) { filter, kind ->
        if (!filter.hides(kind)) return@fold filter
        val group = tree.firstOrNull { it.group == kind.group } ?: return@fold filter
        val sub = group.subs.firstOrNull { it.title == kind.sub } ?: return@fold filter
        filter.toggle(group, sub, kind)
    }

    /** [kinds] hidden, the rest as it was; a channel or group left with nothing shown becomes its wildcard. */
    fun hiding(tree: List<L3FilterGroup>, kinds: Collection<L3Kind>): L3Filter {
        val shown = kinds.filterNot(::hides)
        if (shown.isEmpty()) return this
        var next = L3Filter(hidden + shown.map { it.id })
        for (group in tree) if (shown.any { it.group == group.group }) next = next.collapsed(group)
        return next
    }

    fun hides(kind: L3Kind): Boolean =
        kind.id in hidden || "${kind.group.name}|${kind.sub}|*" in hidden || "${kind.group.name}|*" in hidden

    fun tick(kinds: List<L3Kind>): Tick {
        val off = kinds.count(::hides)
        return when (off) {
            0 -> Tick.ON
            kinds.size -> Tick.OFF
            else -> Tick.SOME
        }
    }

    /** Shows a whole group if it was partly or fully hidden; hides it if it was fully shown. */
    fun toggle(group: L3FilterGroup): L3Filter {
        val within = hidden.filterTo(HashSet()) { it.startsWith("${group.group.name}|") }
        return if (tick(group.kinds) == Tick.ON) L3Filter(hidden - within + group.wildcard) else L3Filter(hidden - within)
    }

    fun toggle(group: L3FilterGroup, sub: L3FilterSub): L3Filter {
        val prefix = "${sub.group.name}|${sub.title}|"
        val within = hidden.filterTo(HashSet()) { it.startsWith(prefix) }
        if (tick(sub.kinds) == Tick.ON) return L3Filter(hidden - within + sub.wildcard).collapsed(group)
        var next = hidden - within
        // Showing one channel of a fully hidden group keeps its other channels hidden.
        if (group.wildcard in next) next = next - group.wildcard + group.subs.filter { it !== sub }.map { it.wildcard }
        return L3Filter(next)
    }

    fun toggle(group: L3FilterGroup, sub: L3FilterSub, kind: L3Kind): L3Filter {
        if (!hides(kind)) return L3Filter(hidden + kind.id).collapsed(group)
        var next = hidden - kind.id
        if (group.wildcard in next) next = next - group.wildcard + group.subs.filter { it !== sub }.map { it.wildcard } + sub.wildcard
        if (sub.wildcard in next) next = next - sub.wildcard + sub.kinds.filter { it != kind }.map { it.id }
        return L3Filter(next)
    }

    /** Replaces a channel with all kinds hidden by its wildcard, and a group with all channels hidden by its own. */
    private fun collapsed(group: L3FilterGroup): L3Filter {
        var next = hidden
        for (sub in group.subs) {
            if (sub.kinds.isNotEmpty() && sub.kinds.all { L3Filter(next).hides(it) } && sub.wildcard !in next && group.wildcard !in next) {
                next = next.filterNotTo(HashSet()) { it.startsWith("${sub.group.name}|${sub.title}|") } + sub.wildcard
            }
        }
        if (group.wildcard !in next && group.subs.all { it.wildcard in next }) {
            next = next.filterNotTo(HashSet()) { it.startsWith("${group.group.name}|") } + group.wildcard
        }
        return L3Filter(next)
    }

    companion object {
        /** Every group hidden, kinds first seen later too. */
        val NONE = L3Filter(L3Group.entries.mapTo(HashSet()) { "${it.name}|*" })

        /** Nothing but [kinds] shown. */
        fun only(tree: List<L3FilterGroup>, kinds: Collection<L3Kind>): L3Filter = NONE.showing(tree, kinds)
    }
}

/**
 * A named signalling filter: the kinds it hides ([L3Filter.hidden]). Applying it restores exactly that filter; a kind
 * first seen later is hidden only if its whole channel or group was hidden when saved. Shared by both SIMs, kept in
 * save order.
 */
data class L3FilterTemplate(val id: String, val name: String, val hidden: Set<String>) {
    companion object {
        /** Maximum name length, to fit a filter chip. */
        const val NAME_MAX = 40

        fun newId(): String = java.util.UUID.randomUUID().toString()

        /** Templates parsed from their stored text; empty for missing or broken text. */
        fun read(text: String?): List<L3FilterTemplate> {
            val list = text?.let { runCatching { org.json.JSONArray(it) }.getOrNull() } ?: return emptyList()
            return (0 until list.length()).mapNotNull { index ->
                val json = list.optJSONObject(index) ?: return@mapNotNull null
                val id = json.optString("id").ifEmpty { return@mapNotNull null }
                val hidden = json.optJSONArray("hidden") ?: return@mapNotNull null
                L3FilterTemplate(id, json.optString("name"), (0 until hidden.length()).map { hidden.optString(it) }.filter { it.isNotEmpty() }.toSet())
            }
        }

        fun write(list: List<L3FilterTemplate>): String = org.json.JSONArray(
            list.map { template ->
                org.json.JSONObject().put("id", template.id).put("name", template.name).put("hidden", org.json.JSONArray(template.hidden.sorted()))
            },
        ).toString()

        /**
         * One-line summary of a filter, for a template saved without a name: the groups shown, partly shown ones via
         * [partly] ("RRC NR, NAS (part)"); if fewer are hidden than shown, the hidden ones via [allBut] ("All but IMS,
         * NAS (part)"); [nothing] when every group is hidden.
         */
        fun summary(filter: L3Filter, tree: List<L3FilterGroup>, partly: (String) -> String, allBut: (String) -> String, nothing: String): String {
            val ticks = tree.map { it.group.title to filter.tick(it.kinds) }
            val on = ticks.filter { it.second == Tick.ON }.map { it.first }
            val some = ticks.filter { it.second == Tick.SOME }.map { it.first }
            val off = ticks.filter { it.second == Tick.OFF }.map { it.first }
            return when {
                on.isEmpty() && some.isEmpty() -> nothing
                off.size + some.size in 1 until on.size -> allBut((off + some.map(partly)).joinToString(", "))
                else -> (on + some.map(partly)).joinToString(", ")
            }
        }
    }
}
