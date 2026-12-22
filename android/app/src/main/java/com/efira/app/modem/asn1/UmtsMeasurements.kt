package com.efira.app.modem.asn1

import com.efira.app.modem.Rat
import com.efira.app.modem.qc.wcdmaBandForUarfcn

/**
 * 3G measurements (TS 25.331 8.4, 14.1–14.6): the events a network orders with Measurement Control and the phone's
 * reports. A report names its event only by number, so the thresholds are kept from the order.
 */
internal class UmtsMeasurements(private val lteLabel: (Int) -> String) {
    /** By SIM and measurement identity: its events ("2d"), each with the condition as written after it ("< −105 dBm"). */
    private val asked = HashMap<Pair<Int, Int>, Map<String, String>>()

    /** By SIM: the compressed-mode patterns under way, gaps for measuring another carrier or RAT. */
    private val gaps = HashMap<Int, HashSet<String>>()

    fun clear(sim: Int) {
        asked.keys.removeAll { it.first == sim }
        gaps.remove(sim)
    }

    /** Measurement Control: the events of the measurement it sets up or changes, or of the one it ends. */
    fun order(sim: Int, tree: AsnNode, out: MutableList<MessageFact>) {
        val key = sim to (tree.find("measurementIdentity")?.value?.toIntOrNull() ?: return)
        val command = tree.find("measurementCommand")?.children?.firstOrNull()
        if (command?.name == "release") {
            asked.remove(key)?.let { out += MessageFact(FactKind.MEASURES_OFF, it.keys.joinToString(" · ")) }
        } else if (command != null) {
            val events = LinkedHashMap<String, String>()
            collect(command, events)
            if (events.isEmpty()) return
            asked[key] = events
            out += MessageFact(FactKind.MEASURES, events.entries.joinToString(" · ") { (event, condition) -> "$event $condition".trim() })
        }
    }

    /** Patterns a message starts or stops ("tgps-Status"), reported when the first starts and the last stops. */
    fun gaps(sim: Int, tree: AsnNode, out: MutableList<MessageFact>) {
        val listed = (tree.find("tgp-SequenceShortList") ?: tree.find("tgp-SequenceList"))?.children ?: return
        val running = gaps.getOrPut(sim) { HashSet() }
        val before = running.isNotEmpty()
        for (pattern in listed) {
            val id = pattern.child("tgpsi")?.value ?: continue
            when (pattern.child("tgps-Status")?.children?.firstOrNull()?.name) {
                "activate" -> running += id
                "deactivate" -> running -= id
            }
        }
        if (running.isNotEmpty() != before) out += MessageFact(if (before) FactKind.GAPS_OFF else FactKind.GAPS_ON_ANY)
    }

    private fun collect(node: AsnNode, into: MutableMap<String, String>) {
        // "e1a", "event2d"; the traffic volume's events are a value beside their threshold.
        val event = EVENT.matchEntire(node.name)?.groupValues?.get(1) ?: node.child("eventID")?.value?.removePrefix("e")
        if (event != null) into[event] = condition(event, node) else node.children.forEach { collect(it, into) }
    }

    private fun condition(event: String, node: AsnNode): String {
        fun level(field: String) = node.find(field)?.value?.toIntOrNull()?.let(::level)
        fun below(value: String?) = value?.let { "< $it" }
        fun above(value: String?) = value?.let { "> $it" }
        val bytes = node.child("reportingThreshold")?.value?.removePrefix("th")?.let { if (it.endsWith("k")) it.dropLast(1) + " kB" else "$it B" }
        val power = node.child("transmittedPowerThreshold")?.value?.toIntOrNull()?.let(::dbm)
        return when (event) {
            // The range below the best cell, in half dB.
            "1a", "1b" -> node.child("reportingRange")?.value?.toIntOrNull()?.let(::decibels)
            "1e", "2f" -> above(level("thresholdUsedFrequency") ?: level("usedFreqThreshold"))
            "1f", "2d" -> below(level("thresholdUsedFrequency") ?: level("usedFreqThreshold"))
            "2b", "3a" -> listOfNotNull(below(level("usedFreqThreshold") ?: level("thresholdOwnSystem")), above(level("nonUsedFreqThreshold") ?: level("thresholdOtherSystem"))).joinToString(", ")
            "2c" -> above(level("nonUsedFreqThreshold"))
            "2e" -> below(level("nonUsedFreqThreshold"))
            "4a" -> above(bytes)
            "4b" -> below(bytes)
            "6a" -> above(power)
            "6b" -> below(power)
            else -> null
        }.orEmpty()
    }

    /** A threshold on this RAT: from −24 up Ec/N0 in dB, below that RSCP in dBm (10.3.7.19, the range is common). */
    private fun level(value: Int): String = if (value >= -24) decibels(value * 2) else dbm(value)

    /** A measurement report; [channel]: the serving cell's UARFCN where the log gives it. */
    fun report(sim: Int, channel: Int?, tree: AsnNode, out: MutableList<MessageFact>) {
        val report = tree.find("measurementReport") ?: return
        val conditions = report.child("measurementIdentity")?.value?.toIntOrNull()?.let { asked[sim to it] }.orEmpty()
        val measured = report.child("measuredResults")?.children?.firstOrNull()
        val here = measured?.takeIf { it.name == "intraFreqMeasuredResultsList" }?.children.orEmpty().mapNotNull(::cell)
        val lte = tree.find("eutra-EventResults")
        val result = report.child("eventResults")?.children?.firstOrNull()
        val event = when (result?.name) {
            null -> null
            "ue-InternalEventResults" -> result.children.firstOrNull()?.name?.removePrefix("event")
            else -> (result.child("eventID") ?: result.child("trafficVolumeEventIdentity"))?.value?.removePrefix("e")
        } ?: lte?.child("eventID")?.value?.removePrefix("e")
        val threshold = event?.let(conditions::get)?.substringAfter(' ', "").orEmpty()
        when (event) {
            null -> {
                val other = measured?.takeIf { it.name == "interFreqMeasuredResultsList" }?.children?.firstOrNull()
                val carrier = other?.find("uarfcn-DL")?.value?.toIntOrNull()
                val cells = if (other != null) other.child("interFreqCellMeasuredResultsList")?.children.orEmpty().mapNotNull(::cell) else here
                val label = carrier?.let { wcdmaBandForUarfcn(it)?.let { band -> "B$band" } ?: "UARFCN $it" }
                if (cells.isNotEmpty()) out += MessageFact(FactKind.MEAS, listOfNotNull(label, listed(cells)).joinToString(" · "), cells = named(cells, carrier ?: channel))
            }
            in CELLS -> {
                val codes = result?.find("cellMeasurementEventResults")?.child("fdd")?.children.orEmpty().mapNotNull { it.child("primaryScramblingCode")?.value?.toIntOrNull() }
                val cells = codes.map { code -> here.firstOrNull { it.first == code } ?: (code to Reading(null)) }
                out += if (cells.isEmpty()) MessageFact(FactKind.MEAS, event) else MessageFact(CELLS.getValue(event), listed(cells), cells = named(cells, channel))
            }
            "2d" -> out += if (threshold.isEmpty()) MessageFact(FactKind.SIGNAL_WEAK, event) else MessageFact(FactKind.SIGNAL_BELOW, event, threshold)
            "2f" -> out += if (threshold.isEmpty()) MessageFact(FactKind.SIGNAL_GOOD, event) else MessageFact(FactKind.SIGNAL_ABOVE, event, threshold)
            "3c" -> {
                val found = lte?.child("eutra-EventResultsList")?.children.orEmpty().flatMap { item ->
                    val earfcn = item.child("earfcn")?.value?.toIntOrNull() ?: -1
                    item.child("reportedCells")?.children.orEmpty().mapNotNull { it.value?.toIntOrNull() }.map { NamedCell(Rat.LTE, earfcn, it) }
                }
                out += if (found.isEmpty()) MessageFact(FactKind.MEAS, event) else MessageFact(FactKind.MEAS_3C, found.joinToString(", ") { "${lteLabel(it.channel)} · PCI ${it.code}" }, cells = found)
            }
            "4a" -> out += if (threshold.isEmpty()) MessageFact(FactKind.MEAS, event) else MessageFact(FactKind.TRAFFIC_ABOVE, threshold)
            "4b" -> out += if (threshold.isEmpty()) MessageFact(FactKind.MEAS, event) else MessageFact(FactKind.TRAFFIC_BELOW, threshold)
            "6a" -> out += if (threshold.isEmpty()) MessageFact(FactKind.MEAS, event) else MessageFact(FactKind.TRANSMIT_ABOVE, threshold)
            "6b" -> out += if (threshold.isEmpty()) MessageFact(FactKind.MEAS, event) else MessageFact(FactKind.TRANSMIT_BELOW, threshold)
            "6d" -> out += MessageFact(FactKind.TRANSMIT_FULL)
            else -> out += MessageFact(FactKind.MEAS, event)
        }
    }

    /** A measured cell: its scrambling code, RSCP and Ec/N0 (25.133 9.1.1, 9.1.2: codes to the lower edge of their step). */
    private fun cell(item: AsnNode): Pair<Int, Reading>? {
        val fdd = item.child("modeSpecificInfo")?.child("fdd") ?: return null
        val code = fdd.child("primaryCPICH-Info")?.child("primaryScramblingCode")?.value?.toIntOrNull() ?: return null
        return code to Reading(fdd.child("cpich-RSCP")?.value?.toIntOrNull()?.let { it - 116 }, fdd.child("cpich-Ec-N0")?.value?.toIntOrNull()?.let { it - 49 })
    }

    private fun listed(cells: List<Pair<Int, Reading>>): String =
        cells.take(2).joinToString(", ") { (code, reading) -> listOfNotNull("PSC $code", reading.text(Measured.QUALITY)).joinToString(" ") } + if (cells.size > 2) " +${cells.size - 2}" else ""

    private fun named(cells: List<Pair<Int, Reading>>, channel: Int?) = cells.map { (code, reading) -> NamedCell(Rat.WCDMA, channel ?: -1, code, level = reading.level) }

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    private companion object {
        val EVENT = Regex("e(?:vent)?([1-6][a-j])")

        /** Events about cells: which one the phone found, or lost. */
        val CELLS = mapOf(
            "1a" to FactKind.MEAS_1A, "1b" to FactKind.MEAS_1B, "1c" to FactKind.MEAS_1C, "1d" to FactKind.MEAS_1D, "1e" to FactKind.MEAS_1E, "1f" to FactKind.MEAS_1F,
        )
    }
}
