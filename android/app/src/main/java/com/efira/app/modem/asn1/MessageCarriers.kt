package com.efira.app.modem.asn1

import com.efira.app.modem.Rat
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.lteBandForEarfcn

/**
 * A carrier named in an LTE RRC message: in the broadcast for reselection (SIB3 own frequency, SIB5 other LTE, SIB24
 * NR, SIB6 UMTS) or as a measurement object of a reconfiguration.
 */
data class NamedCarrier(
    val rat: Rat,
    /** EARFCN, UARFCN or NR-ARFCN. */
    val channel: Int,
    val band: Int?,
    /** Measurement bandwidth (LTE), MHz. */
    val widthMhz: Double?,
    /** Reselection priority with sub-priority as tenths (0–7.8); null if not given. */
    val priority: Double?,
    /** Source in the message: "SIB3", "SIB5", "SIB24", "SIB6", or "Obj 3" for measurement object 3. */
    val source: String,
    /** Every band the message lists for the channel, [band] first (SIB24: n77 and n78 for one channel). */
    val bands: List<Int> = listOfNotNull(band),
)

/**
 * The [index]th entry of [list], one of the parallel lists that repeat an earlier list's entries in its order to add
 * fields to them (36.331 5.1.2): EARFCNs past 65535, for which the first list has 65535, and sub-priorities.
 */
internal fun AsnNode.entry(list: String, index: Int): AsnNode? = find(list)?.children?.getOrNull(index)

/**
 * Carriers named by LTE System Information or an RRC Connection Reconfiguration, as the message's overview (like the
 * combinations of UE Capability Information). Checked against a Telekom site's SIB3/5/24 and measurement objects.
 */
object MessageCarriers {
    fun isCandidate(message: L3Message): Boolean =
        message.layer == L3Layer.LTE_RRC && (message.name == "System Information" || message.name == "RRC Connection Reconfiguration")

    /** Carriers named in [tree] for the overview; null if none (a lone SIB3, its own frequency, counts as none). */
    fun of(message: L3Message, tree: AsnNode): List<NamedCarrier>? = all(message, tree).takeIf { list -> list.any { it.source != "SIB3" } }

    /** Every carrier named in [tree], including a SIB3's own frequency. */
    fun all(message: L3Message, tree: AsnNode, own: Int? = message.arfcn): List<NamedCarrier> {
        val out = ArrayList<NamedCarrier>()
        when (message.name) {
            "System Information" -> {
                tree.find("sib3")?.let { sib3 ->
                    val serving = sib3.find("cellReselectionServingFreqInfo") ?: return@let
                    val rank = priority(serving, "cellReselectionPriority", sib3.find("cellReselectionServingFreqInfo-v1310"))
                    if (own != null) out += NamedCarrier(Rat.LTE, own, lteBandForEarfcn(own), null, rank, "SIB3")
                }
                tree.find("sib5")?.let { sib5 ->
                    fun carrier(item: AsnNode, suffix: String, far: AsnNode?, sub: AsnNode?) {
                        val channel = (far?.child("dl-CarrierFreq-v9e0") ?: item.child("dl-CarrierFreq$suffix"))?.value?.toIntOrNull() ?: return
                        out += NamedCarrier(
                            Rat.LTE, channel, lteBandForEarfcn(channel), width(item.child("allowedMeasBandwidth$suffix")?.value),
                            priority(item, "cellReselectionPriority$suffix", sub), "SIB5",
                        )
                    }
                    sib5.find("interFreqCarrierFreqList")?.children?.forEachIndexed { index, item ->
                        carrier(item, "", sib5.entry("interFreqCarrierFreqList-v9e0", index), sib5.entry("interFreqCarrierFreqList-v1310", index))
                    }
                    // Rel-12's second list, used even where the first is not full.
                    sib5.find("interFreqCarrierFreqListExt-r12")?.children?.forEachIndexed { index, item ->
                        carrier(item, "-r12", null, sib5.entry("interFreqCarrierFreqListExt-v1310", index))
                    }
                }
                tree.find("carrierFreqListNR-r15")?.children?.forEach { item ->
                    val channel = item.child("carrierFreq-r15")?.value?.toIntOrNull() ?: return@forEach
                    val bands = item.child("multiBandInfoList-r15")?.children.orEmpty().mapNotNull { it.value?.toIntOrNull() }.distinct()
                    out += NamedCarrier(Rat.NR, channel, bands.firstOrNull(), null, priority(item, "cellReselectionPriority-r15"), "SIB24", bands)
                }
                tree.find("sib6")?.find("carrierFreqListUTRA-FDD")?.children?.forEach { item ->
                    val channel = item.child("carrierFreq")?.value?.toIntOrNull() ?: return@forEach
                    out += NamedCarrier(Rat.WCDMA, channel, null, null, priority(item, "cellReselectionPriority"), "SIB6")
                }
            }
            "RRC Connection Reconfiguration" -> {
                tree.find("measObjectToAddModList")?.children?.forEachIndexed { index, item ->
                    val id = item.child("measObjectId")?.value
                    val source = "Obj ${id ?: "?"}"
                    item.find("measObjectEUTRA")?.let { lte ->
                        val far = tree.entry("measObjectToAddModList-v9e0", index)?.child("measObjectEUTRA-v9e0")?.child("carrierFreq-v9e0")
                        val channel = (far ?: lte.child("carrierFreq-r13") ?: lte.child("carrierFreq"))?.value?.toIntOrNull() ?: return@let
                        out += NamedCarrier(Rat.LTE, channel, lteBandForEarfcn(channel), width(lte.child("allowedMeasBandwidth")?.value), null, source)
                    }
                    item.find("measObjectNR-r15")?.let { nr ->
                        val channel = nr.child("carrierFreq-r15")?.value?.toIntOrNull() ?: return@let
                        out += NamedCarrier(Rat.NR, channel, nr.child("bandNR-r15")?.child("setup")?.value?.toIntOrNull(), null, null, source)
                    }
                    item.find("measObjectUTRA")?.let { utra ->
                        val channel = utra.child("carrierFreq")?.value?.toIntOrNull() ?: return@let
                        out += NamedCarrier(Rat.WCDMA, channel, null, null, null, source)
                    }
                }
            }
        }
        return out
    }

    /** As text, one carrier per line: "B7  3050  20 MHz  P3  SIB5". */
    fun text(carriers: List<NamedCarrier>): String = carriers.joinToString("\n") { carrier ->
        listOfNotNull(
            label(carrier),
            carrier.channel.toString(),
            carrier.widthMhz?.let { "${number(it)} MHz" },
            carrier.priority?.let { "P${number(it)}" },
            carrier.source,
        ).joinToString("  ")
    }

    fun label(carrier: NamedCarrier): String = when (carrier.rat) {
        Rat.NR -> carrier.band?.let { "n$it" } ?: "NR"
        Rat.LTE -> carrier.band?.let { "B$it" } ?: "LTE"
        else -> carrier.rat.label
    }

    fun number(value: Double): String = if (value % 1.0 == 0.0) value.toInt().toString() else String.format(java.util.Locale.US, "%.1f", value)

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    /** Priority 0–7 plus sub-priority "oDot2"… "oDot8" as tenths, in [node] itself or, for LTE's lists, in [beside]. */
    internal fun priority(node: AsnNode, field: String, beside: AsnNode? = null): Double? {
        val whole = node.child(field)?.value?.toIntOrNull() ?: return null
        val sub = (node.children + beside?.children.orEmpty()).firstOrNull { it.name.startsWith("cellReselectionSubPriority") }
        return whole + (sub?.value?.removePrefix("oDot")?.toIntOrNull() ?: 0) / 10.0
    }

    /** AllowedMeasBandwidth "mbw6"… "mbw100" (resource blocks) as MHz. */
    private fun width(value: String?): Double? = when (value) {
        "mbw6" -> 1.4
        "mbw15" -> 3.0
        "mbw25" -> 5.0
        "mbw50" -> 10.0
        "mbw75" -> 15.0
        "mbw100" -> 20.0
        else -> null
    }
}
