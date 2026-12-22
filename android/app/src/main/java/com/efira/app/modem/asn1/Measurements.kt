package com.efira.app.modem.asn1

/** "−95 dBm". */
internal fun dbm(level: Int): String = "$level dBm".replace('-', '−')

/** A value in half dB: "−9 dB", "−13.5 dB". */
internal fun decibels(halves: Int): String = ((if (halves % 2 == 0) (halves / 2).toString() else (halves / 2.0).toString()) + " dB").replace('-', '−')

/** What a measurement event compares: a level (RSRP, RSCP, RSSI), a quality (RSRQ, Ec/N0) or SINR. */
internal enum class Measured { LEVEL, QUALITY, SINR }

/** A cell's reported values: level in dBm, quality and SINR in half dB. */
internal class Reading(val level: Int?, val quality: Int? = null, val sinr: Int? = null) {
    /** "−95 dBm", and beside the level what an event on [measured] compared: "−95 dBm −13 dB". */
    fun text(measured: Measured): String? = listOfNotNull(
        level?.let(::dbm),
        when (measured) {
            Measured.LEVEL -> null
            Measured.QUALITY -> quality?.let(::decibels)
            Measured.SINR -> sinr?.let { decibels(it) + " SINR" }
        },
    ).joinToString(" ").ifEmpty { null }
}

/** An event's threshold: [value] in dBm for a level, in half dB for the others. */
internal class Edge(val measured: Measured, val value: Int) {
    /**
     * Beyond what a serving cell can have: networks turn a condition off this way, as with A5's first threshold at
     * −43 dBm, met at any level.
     */
    val high: Boolean get() = value >= when (measured) {
        Measured.LEVEL -> -70
        Measured.QUALITY -> -5 * 2
        Measured.SINR -> 30 * 2
    }
    val low: Boolean get() = value <= when (measured) {
        Measured.LEVEL -> -135
        Measured.QUALITY, Measured.SINR -> -20 * 2
    }

    override fun toString(): String = when (measured) {
        Measured.LEVEL -> dbm(value)
        Measured.QUALITY -> decibels(value)
        Measured.SINR -> decibels(value) + " SINR"
    }

    companion object {
        /**
         * A threshold field: the chosen quantity's code, whose range has its own offset (36.331 and 38.331, the
         * thresholds' field descriptions; 0.5 dB steps but for levels). [nr]: from an NR report configuration, whose
         * "rsrp" and "rsrq" are NR's unless the field's name says EUTRA.
         */
        fun of(field: AsnNode?, nr: Boolean): Edge? {
            var node = field ?: return null
            val lte = !nr || "EUTRA" in node.name
            while (node.value == null) node = node.children.firstOrNull() ?: return null
            val code = node.value?.toIntOrNull() ?: return null
            return when (node.name) {
                "threshold-RSRP", "rsrp" -> Edge(Measured.LEVEL, code - if (lte) 140 else 156)
                "threshold-RSRQ", "rsrq" -> Edge(Measured.QUALITY, code - if (lte) 40 else 87)
                "sinr", "nr-SINR-r15", "aN-Threshold1-r13", "a5-Threshold2-r13" -> Edge(Measured.SINR, code - 46)
                "nr-RSRP-r15" -> Edge(Measured.LEVEL, code - 156)
                "nr-RSRQ-r15" -> Edge(Measured.QUALITY, code - 87)
                "utra-RSCP", "utra-FDD-RSCP-r16" -> Edge(Measured.LEVEL, code - 115)
                "utra-EcN0", "utra-FDD-EcN0-r16" -> Edge(Measured.QUALITY, code - 49)
                "b1-ThresholdGERAN", "b2-Threshold2GERAN" -> Edge(Measured.LEVEL, code - 110)
                else -> null
            }
        }
    }
}

/** What a report configuration reports: an event ("A3") on its condition, a neighbour's CGI, or neither (periodic strongest cells). */
internal class Trigger(
    val event: String?,
    val identity: Boolean,
    /** The serving cell's threshold: above it for A1, below it for A2, A5 and B2. */
    val here: Edge? = null,
    /** The neighbour's threshold, to be above it (A4, A5, B1, B2). */
    val there: Edge? = null,
    /** How much better than the serving cell a neighbour must be, in half dB (A3, A6), and by what. */
    private val offset: Int? = null,
    private val compared: Measured = Measured.LEVEL,
) {
    val servingBy: Measured get() = here?.measured ?: compared
    val neighbourBy: Measured get() = there?.measured ?: compared

    /** False if the serving cell meets the event's condition at any level, or the condition is unknown. */
    val servingCounts: Boolean get() = here != null && !(if (event == "A1") here.low else here.high)

    /**
     * The condition as written after the event's carrier: "< −110 dBm" of the serving cell, "> −105 dBm" of a neighbour,
     * "< −110, > −105 dBm" of both, "+2 dB" over the serving cell. Empty if any level meets it or it is unknown.
     */
    val condition: String get() {
        if (offset != null) {
            return (if (offset > 0) "+" else "") + decibels(offset) + when (compared) {
                Measured.LEVEL -> ""
                Measured.QUALITY -> " RSRQ"
                Measured.SINR -> " SINR"
            }
        }
        val own = here?.takeIf { servingCounts }?.let { (if (event == "A1") "> " else "< ") + it }
        val other = there?.takeUnless { it.low }?.let { "> $it" }
        if (own == null || other == null) return own ?: other.orEmpty()
        // The same unit is written once.
        return (if (here?.measured == there?.measured) own.substringBeforeLast(" dB") else own) + ", " + other
    }

    companion object {
        /** From an entry of reportConfigToAddModList; [nr] for an NR one. */
        fun of(item: AsnNode, nr: Boolean): Trigger {
            // "eventA3", "eventA6-r10", "eventB1-NR-r15": the trigger's chosen event.
            val choice = item.find("eventId")?.children?.firstOrNull()
            val event = choice?.name?.removePrefix("event")?.substringBefore('-')
            // LTE's Rel-13 SINR trigger has its own thresholds, which replace the event's.
            val setup = item.find("rs-sinr-Config-r13")?.find("setup")?.takeIf { it.find("triggerQuantity-v1310")?.value == "sinr" }
            fun field(name: String) = if (setup != null) setup.find(if (name.endsWith("2")) "a5-Threshold2-r13" else "aN-Threshold1-r13")
            else choice?.children?.firstOrNull { it.name.startsWith("${event?.lowercase()}-$name") }
            val first = Edge.of(field(if (event == "A5" || event == "B2") "Threshold1" else "Threshold"), nr)
            val offset = choice?.children?.firstOrNull { "Offset" in it.name }
            val compared = when {
                setup != null || offset?.children?.firstOrNull()?.name == "sinr" -> Measured.SINR
                offset?.children?.firstOrNull()?.name == "rsrq" || item.find("triggerQuantity")?.value == "rsrq" -> Measured.QUALITY
                else -> Measured.LEVEL
            }
            return Trigger(
                event, identity = item.find("purpose")?.value == "reportCGI" || item.find("reportCGI") != null,
                here = first.takeIf { event == "A1" || event == "A2" || event == "A5" || event == "B2" },
                there = if (event == "A5" || event == "B2") Edge.of(field("Threshold2"), nr) else first.takeIf { event == "A4" || event == "B1" },
                offset = (offset?.value ?: offset?.children?.firstOrNull()?.value)?.toIntOrNull(), compared = compared,
            )
        }

        private val NUMBER = Regex("[+−]?\\d+(?:\\.\\d+)?")

        /**
         * Measurements by event, each with its carrier and condition, on one line: "A2 B3 < −110/−118 dBm · A5 B7/B20 >
         * −105 dBm". Carriers with the same conditions stand together; of conditions alike but for the number, the rest is
         * written once.
         */
        fun listed(measurements: Collection<Triple<String, String?, String>>): String = measurements.groupBy { it.first }.entries.sortedBy { it.key }.flatMap { (event, all) ->
            all.groupBy({ it.second }, { it.third }).entries.groupBy({ joined(it.value) }, { it.key })
                .map { (condition, carriers) -> listOf(event, carriers.filterNotNull().joinToString("/"), condition).filter { it.isNotEmpty() }.joinToString(" ") }
        }.joinToString(" · ")

        private fun joined(conditions: List<String>): String =
            conditions.filter { it.isNotEmpty() }.distinct().groupBy { NUMBER.replace(it, "#") }.entries.joinToString(" / ") { (shape, alike) ->
                if (shape.count { it == '#' } != 1) return@joinToString alike.joinToString(" / ")
                shape.replace("#", alike.map { NUMBER.find(it)!!.value }.sortedByDescending { it.replace('−', '-').toDouble() }.joinToString("/"))
            }
    }
}
