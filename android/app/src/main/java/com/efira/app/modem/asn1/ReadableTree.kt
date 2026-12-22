package com.efira.app.modem.asn1

/**
 * Makes a decoded message human-readable: broadcast identities as numbers instead of schema bits (TAC and cell ID in
 * decimal with hex, LTE's split into eNB and cell; MCC and MNC as digits; the frame an LTE MIB was sent in), dates, and
 * measured levels and network thresholds with their dBm or dB; places and speeds in degrees, metres and km/h
 * ([PlaceValues]). Display only: code that reads the tree (gNB ID length, carriers, summaries) uses it as decoded.
 */
object ReadableTree {
    fun of(node: AsnNode): AsnNode = of(node, null)

    private fun of(node: AsnNode, parent: String?): AsnNode {
        if (node.children.isEmpty()) {
            val value = node.value ?: return node
            return (readable(node.name, value) ?: level(node.name, parent, value) ?: PlaceValues.fix(node.name, value))?.let { AsnNode(node.name, it, emptyList()) } ?: node
        }
        digits(node)?.let { return AsnNode(node.name, it, emptyList()) }
        // LTE sidelink events (V1, V2) give hysteresis in hundredths, not half dB (36.331 Hysteresis).
        val sidelink = node.name == "event" && node.children.firstOrNull { it.name == "eventId" }?.children?.firstOrNull()?.name?.startsWith("eventV") == true
        val context = if (sidelink) null else node.name
        val place = PlaceValues.of(node)
        return AsnNode(node.name, node.value, node.children.map { child -> place?.meaning(child)?.let { AsnNode(child.name, "${child.value} ($it)", emptyList()) } ?: of(child, context) })
    }

    /**
     * A level's value with its meaning (TS 36.331, 38.331). Measured: the table step's range, "88 (-69 … -68 dBm)", as
     * a report gives the step, not the level. Network threshold: its single value, "40 (-116 dBm)". Event offset or
     * hysteresis: half dB, "6 (3 dB)".
     */
    private fun level(name: String, parent: String?, value: String): String? {
        val number = value.toIntOrNull() ?: return null
        val text = when (val reading = reading(name, parent) ?: return null) {
            is Reading.Measured -> reading.scale.measured(number)
            // LTE s-Measure 0: neighbours are measured regardless of the serving level.
            is Reading.Threshold -> if (name == "s-Measure" && number == 0) "off" else reading.scale.threshold(number)
            Reading.HalfDecibels -> if (number in -30..30) "${decibels(number)} dB" else null
        }
        return text?.let { "$value ($it)" }
    }

    private sealed interface Reading {
        class Measured(val scale: Scale) : Reading
        class Threshold(val scale: Scale) : Reading
        object HalfDecibels : Reading
    }

    /**
     * What a field's numbers mean, by its name and its parent's (TS 36.331, 38.331). NR uses the same three names
     * (rsrp, rsrq, sinr) for measured levels (MeasQuantityResults), measured LTE levels (…EUTRA), event triggers
     * (MeasTriggerQuantity) and neighbour offsets (MeasTriggerQuantityOffset); LTE's idle levels reuse the names of the
     * NR ones LTE carries.
     */
    private fun reading(name: String, parent: String?): Reading? = when (name) {
        "rsrp", "rsrq", "sinr" -> when {
            parent == null -> null
            // NR results, per cell and per beam.
            parent.substringBefore("-r") in NR_RESULTS -> Reading.Measured(nr(name))
            // LTE results in NR: MeasResultEUTRA's measResult.
            parent == "measResult" || parent == "targetCellMeas-r18" -> Reading.Measured(lte(name))
            // Event thresholds a1-Threshold … a5-Threshold2, b2-Threshold1; LTE b1-ThresholdEUTRA, b2-Threshold2EUTRA.
            "Threshold" in parent -> Reading.Threshold(if ("EUTRA" in parent) lte(name) else nr(name))
            // a3-Offset, a6-Offset.
            "Offset" in parent -> Reading.HalfDecibels
            else -> null
        }
        // Measured, LTE: reports, serving carriers, failure and logged results; NR idle results of an LTE cell.
        "rsrpResult", "rsrpResult-r9", "rsrpResult-r10", "rsrpResult-r11", "rsrpResultSCell-r10", "rsrpResultNCell-r10",
        "rsrpResultSCell-r13", "rsrpResultNCell-r13", "rsrp-ResultEUTRA-r16" -> Reading.Measured(Scale.LTE_RSRP)
        "rsrqResult", "rsrqResult-r9", "rsrqResult-r10", "rsrqResult-r11", "rsrqResultSCell-r10", "rsrqResultNCell-r10" -> Reading.Measured(Scale.LTE_RSRQ)
        "rs-sinr-Result-r13", "rs-sinr-Result-r15" -> Reading.Measured(Scale.SINR)
        // LTE extended ranges (Rel-12, 13), for levels beyond the original field's lowest or highest step.
        "measResultPCell-v1250", "measResult-v1250", "measResultSCell-v1250", "measResultBestNeighCell-v1250", "measResultLastServCell-v1250",
        "measResultServCell-v1250", "measResultFailedCell-v1250", "rsrqResultSCell-r13", "rsrqResultNCell-r13", "rsrq-ResultEUTRA-r16" ->
            Reading.Measured(Scale.LTE_RSRQ_EXTENDED)
        "measResultPCell-v1360", "measResult-v1360", "rsrpResultNCell-v1360", "measResultLastServCell-v1360", "measResultServCell-v1360",
        "measResultFailedCell-v1360" -> Reading.Measured(Scale.LTE_RSRP_EXTENDED)
        // NR results in LTE (MeasResultNR-r15, SFTD); the same names hold LTE idle results (MeasResultIdle-r15), whose
        // RSRQ uses the extended range (RSRQ-Range-r13).
        "rsrpResult-r15" -> Reading.Measured(if (parent == "measResultServingCell-r15" || parent == "measResult-r15") Scale.LTE_RSRP else Scale.NR_RSRP)
        "rsrqResult-r15" -> Reading.Measured(if (parent == "measResultServingCell-r15" || parent == "measResult-r15") Scale.LTE_RSRQ_EXTENDED else Scale.NR_RSRQ)
        // NR idle and early measurements, in NR and LTE; SFTD; Rel-19 L1.
        "rsrp-Result", "rsrp-Result-r16", "ssb-RSRP-Result-r16", "rsrpResultNR-r16", "l1-RSRP-r19" -> Reading.Measured(Scale.NR_RSRP)
        "rsrq-Result-r16", "ssb-RSRQ-Result-r16", "rsrqResultNR-r16" -> Reading.Measured(Scale.NR_RSRQ)
        // Thresholds, LTE: events (ThresholdEUTRA), NR for B1 and B2 (ThresholdNR-r15), RS-SINR; s-Measure, the serving
        // level below which neighbours are measured.
        "threshold-RSRP", "s-Measure" -> Reading.Threshold(Scale.LTE_RSRP)
        "threshold-RSRQ" -> Reading.Threshold(Scale.LTE_RSRQ)
        "nr-RSRP-r15" -> Reading.Threshold(Scale.NR_RSRP)
        "nr-RSRQ-r15" -> Reading.Threshold(Scale.NR_RSRQ)
        "nr-SINR-r15", "aN-Threshold1-r13", "a5-Threshold2-r13" -> Reading.Threshold(Scale.SINR)
        // Thresholds, NR: beams counted into a cell's level (ThresholdNR), s-Measure (s-MeasureConfig), beams eligible
        // for random access.
        "thresholdRSRP", "ssb-RSRP", "csi-RSRP", "rsrp-ThresholdSSB", "rsrp-ThresholdSSB-SUL", "rsrp-ThresholdCSI-RS",
        "msgA-RSRP-Threshold-r16", "msgA-RSRP-ThresholdSSB-r16" -> Reading.Threshold(Scale.NR_RSRP)
        "thresholdRSRQ" -> Reading.Threshold(Scale.NR_RSRQ)
        "thresholdSINR" -> Reading.Threshold(Scale.SINR)
        // LTE A3 and A6 offsets (NR's are the rsrp, rsrq or sinr inside them).
        "a3-Offset", "a6-Offset-r10", "a3-Offset-r16" -> Reading.HalfDecibels
        // Event hysteresis, LTE and NR only: 3G's (TS 25.331) has the same name but a different step.
        else -> if (hysteresis(name) && parent != null && event(parent)) Reading.HalfDecibels else null
    }

    private fun nr(name: String) = when (name) {
        "rsrp" -> Scale.NR_RSRP
        "rsrq" -> Scale.NR_RSRQ
        else -> Scale.SINR
    }

    private fun lte(name: String) = when (name) {
        "rsrp" -> Scale.LTE_RSRP
        "rsrq" -> Scale.LTE_RSRQ
        else -> Scale.SINR
    }

    /**
     * "hysteresis", "hysteresis-r16" and later, NR "a3-Hysteresis-r18"; not "hysteresisLocation-r17" or the height
     * hysteresis "h1-Hysteresis-r18".
     */
    private fun hysteresis(name: String): Boolean =
        name == "hysteresis" || name.startsWith("hysteresis-r") || name.startsWith("a") && name.substringAfter('-').startsWith("Hysteresis-r")

    /**
     * Parents of LTE/NR event hysteresis: LTE "event"; NR "eventA3", "condEventA3", "eventB1-UTRA-FDD-r16"; but not
     * 3G "event2a".
     */
    private fun event(name: String): Boolean {
        if (name == "event") return true
        val rest = when {
            name.startsWith("event") -> name.substring(5)
            name.startsWith("condEvent") -> name.substring(9)
            else -> return false
        }
        return rest.length >= 2 && rest[0].isUpperCase() && rest[1].isDigit()
    }

    /**
     * Parents of NR MeasQuantityResults (TS 38.331) with the release suffix ("-r16") removed; none of them has "-r"
     * earlier in the name.
     */
    private val NR_RESULTS = setOf("resultsSSB-Cell", "resultsCSI-RS-Cell", "ssb-Results", "csi-RS-Results", "best-ssb-Results")

    /**
     * A level mapping table. Reported (TS 36.133 9.1, TS 38.133 10.1): step n, 1 to [top] − 1, covers (n − [offset]) up
     * to the next step, in half dB if [halves], else whole; 0 is everything below step 1, [top] everything from it. LTE
     * extended ranges add steps [below] to −1 and [top] + 1 to [above], each one step further out: [below] is
     * everything under the next step, [above] everything from itself; 0 and [top] keep their meaning. As a threshold
     * (TS 36.331, 38.331): the level (n − [limit]), the upper end of step n for RSRP and SINR, the lower one for RSRQ,
     * per the specs.
     */
    private enum class Scale(val offset: Int, val limit: Int, val halves: Boolean, val top: Int, val unit: String, val below: Int = 0, val above: Int = top) {
        /** 36.133 table 9.1.4-1: −140 to −44 dBm. */
        LTE_RSRP(141, 140, false, 97, "dBm"),

        /** With RSRP-Range-v1360 (Rel-13): from −156 dBm. */
        LTE_RSRP_EXTENDED(141, 140, false, 97, "dBm", below = -17),

        /** 36.133 table 9.1.7-1: −19.5 to −3 dB. */
        LTE_RSRQ(40, 40, true, 34, "dB"),

        /** With RSRQ-Range-v1250 and -r13 (Rel-12, 13): −34 to 2.5 dB. */
        LTE_RSRQ_EXTENDED(40, 40, true, 34, "dB", below = -30, above = 46),

        /** 38.133 table 10.1.6.1-1 (SS and CSI-RS): −156 to −31 dBm. */
        NR_RSRP(157, 156, false, 126, "dBm"),

        /** 38.133 table 10.1.11.1-1: −43 to 20 dB. */
        NR_RSRQ(87, 87, true, 127, "dB"),

        /** 38.133 table 10.1.16.1-1, same for LTE RS-SINR (36.133 9.1.17): −23 to 40 dB. */
        SINR(47, 46, true, 127, "dB");

        private val step: Int get() = if (halves) 1 else 2

        fun measured(reported: Int): String? {
            // Start of step n in half dB; extended steps lie one step further out.
            fun level(n: Int) = (n - offset + if (n < 0) 1 else if (n > top) -1 else 0) * step
            fun from(n: Int) = "${decibels(level(n))} … ${decibels(level(n) + step)} $unit"
            return when {
                reported == below && below < 0 -> "< ${decibels(level(below + 1))} $unit"
                reported in below + 1..-1 -> from(reported)
                reported == 0 -> "< ${decibels(level(1))} $unit"
                reported in 1 until top -> from(reported)
                reported == top -> "≥ ${decibels(level(top))} $unit"
                reported in top + 1 until above -> from(reported)
                reported == above && above > top -> "≥ ${decibels(level(above))} $unit"
                else -> null
            }
        }

        fun threshold(set: Int): String? = when {
            // NR RSRP 127 means infinity (38.331 RSRP-Range): the event never triggers.
            this == NR_RSRP && set == 127 -> "∞"
            set in 0..top -> "${decibels((set - limit) * step)} $unit"
            else -> null
        }
    }

    /** Half dB formatted as the tables write them: "-69", "-10.5". */
    private fun decibels(halves: Int): String = if (halves % 2 == 0) (halves / 2).toString() else (halves / 2.0).toString()

    /** MCC or MNC digit list as a string: "255", "06". */
    private fun digits(node: AsnNode): String? {
        if ((node.name != "mcc" && node.name != "mnc") || node.value != null) return null
        if (node.children.isEmpty() || node.children.any { it.children.isNotEmpty() || it.value?.toIntOrNull() !in 0..9 }) return null
        return node.children.joinToString("") { it.value.orEmpty() }
    }

    private fun readable(name: String, value: String): String? {
        val (number, bits) = bits(value) ?: return null
        return when {
            name == "trackingAreaCode" && (bits == 16 || bits == 24) -> "$number (${hex(number, bits)})"
            // LTE, 28 bits: eNB in the first 20, cell in the last 8.
            name == "cellIdentity" && bits == 28 -> "$number (${hex(number, bits)}) · eNB ${number ushr 8}, cell ${number and 0xFF}"
            // NR, 36 bits: the gNB/cell split is network-defined, so the NCI is shown whole.
            name == "cellIdentity" && bits == 36 -> "$number (${hex(number, bits)})"
            // The LTE MIB carries the SFN's top 8 bits: it was sent in the 4 frames starting here.
            name == "systemFrameNumber" && bits == 8 -> "$value · SFN ${number shl 2}"
            // AbsoluteTimeInfo (logged measurements): YYMMDDhhmmss, a decimal digit in each four bits.
            name.startsWith("absoluteTime") && bits == 48 -> date(number)
            else -> null
        }
    }

    /** "2026-06-09 16:47:40" of AbsoluteTimeInfo's digits; null if they are no date. */
    private fun date(digits: Long): String? {
        val pairs = "%012x".format(digits).chunked(2).map { it.toIntOrNull() ?: return null }
        if (pairs[1] !in 1..12 || pairs[2] !in 1..31 || pairs[3] > 23 || pairs[4] > 59 || pairs[5] > 60) return null
        return "20%02d-%02d-%02d %02d:%02d:%02d".format(java.util.Locale.ROOT, *pairs.toTypedArray())
    }

    /** "0x31A5": as many hex digits as the bits need. */
    private fun hex(number: Long, bits: Int): String = "0x%0${(bits + 3) / 4}X".format(number)

    /**
     * A bit string in decoder notation ("'0101'B", or "0056300de0 (36 bits)" left-aligned) as a number and its length.
     */
    internal fun bits(value: String): Pair<Long, Int>? {
        if (value.length >= 3 && value.startsWith("'") && value.endsWith("'B")) {
            val body = value.substring(1, value.length - 2)
            if (body.isEmpty() || body.length > 62 || body.any { it != '0' && it != '1' }) return null
            return body.toLong(2) to body.length
        }
        val count = value.substringAfter(" (", "").removeSuffix(" bits)").toIntOrNull() ?: return null
        val hex = value.substringBefore(' ')
        if (count !in 1..60 || hex.length * 4 < count || hex.length > 15) return null
        val whole = hex.toLongOrNull(16) ?: return null
        return (whole ushr (hex.length * 4 - count)) to count
    }
}
