package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/**
 * A base station vendor the broadcast can point to (LTE: [VendorGuess], NR: [NrVendorGuess]). In Open RAN the vendor is
 * whoever's CU software builds the broadcast, not whoever made the radios: 1&1 uses NEC radios with Rakuten Symphony
 * (Altiostar) RAN software.
 */
enum class RanVendor(val title: String) {
    HUAWEI("Huawei"), ERICSSON("Ericsson"), NOKIA("Nokia"), SAMSUNG("Samsung"), ZTE("ZTE"), RAKUTEN("Rakuten"),
    BULAT("Bulat"),
}

/**
 * LTE broadcast values set by vendor defaults (P. Clarke, "LTE Vendor Recognition from Layer 3 Signalling information",
 * pedroc.co.uk): SIB1 p-Max, SIB2 deltaFList-PUCCH and
 * preamble power ramping, SIB3 intra-frequency presenceAntennaPort1 and neighCellConfig. Null until the SIB is seen.
 * The Release 10 PUCCH offsets are not in that source, see [VendorGuess].
 */
data class VendorClues(
    /** SIB1 has p-Max (any value); null until SIB1. */
    val pMax: Boolean? = null,
    /** deltaF-PUCCH-Format1, 1b, 2, 2a, 2b in dB. */
    val deltaF: List<Int>? = null,
    val rampingStep: Int? = null,
    val targetPower: Int? = null,
    val antennaPort1: Boolean? = null,
    /** neighCellConfig's two bits, e.g. "01". */
    val neighCellConfig: String? = null,
    /** deltaF-PUCCH-Format3-r10 and Format1bCS-r10 in dB (SIB2 uplinkPowerControlCommon-v1020); null where SIB2 omits them. */
    val deltaFR10: List<Int>? = null,
) {
    val broadcastSeen: Boolean get() = deltaF != null || rampingStep != null || antennaPort1 != null
}

/**
 * Guesses the vendor from [VendorClues]: each matching default scores a point (deltaFList-PUCCH, the strongest clue,
 * three). The top vendor wins with at least four points and a lead of two; otherwise none. Operators change these
 * values, so this is a likelihood. On German networks Telekom and Vodafone cells read as Huawei (deltaF, -104 dBm and
 * no p-Max match, SIB3 doesn't), an O2 cell as Nokia (deltaF, p-Max 23, neighCellConfig 00, antenna port 1).
 *
 * Nokia's deltaFList-PUCCH is 0/1/0/0/0 on some networks and Ericsson's 0/3/0/0/0 on others. The Release 10 offsets
 * tell them apart: Format1bCS is 1 dB on Nokia and 2 dB on every Ericsson eNB seen. Huawei mostly omits both, or sends
 * 1 / 2 dB.
 *
 * Rakuten is in neither source: its values are those of 1&1's LTE cells (14 eNBs on B1 and B7, all identical), built
 * by the same Rakuten Symphony software as its NR ([NrVendorGuess]). Its deltaF matches no other vendor's.
 *
 * Nor is Bulat: its values are one eNB's (three cells on B3, all identical), on a site built with Bulat's LTE-1800
 * stations. Its deltaF, too, matches no other vendor's.
 */
object VendorGuess {
    private class Defaults(
        val vendor: RanVendor, val deltaF: List<Int>, val rampingStep: Int, val targetPower: Int, val pMax: Boolean,
        val antennaPort1: Boolean, val neighCellConfig: String, val deltaFR10: List<Int>? = null,
    )

    private val ERICSSON_DELTA_F = listOf(0, 3, 0, 0, 0)
    private val NOKIA_R10 = listOf(0, 1)

    private val DEFAULTS = listOf(
        Defaults(RanVendor.HUAWEI, listOf(0, 3, 1, 2, 2), 2, -104, pMax = false, antennaPort1 = false, neighCellConfig = "01", deltaFR10 = listOf(1, 2)),
        Defaults(RanVendor.ERICSSON, ERICSSON_DELTA_F, 4, -110, pMax = false, antennaPort1 = false, neighCellConfig = "10", deltaFR10 = listOf(0, 2)),
        Defaults(RanVendor.NOKIA, listOf(0, 1, 0, 0, 0), 2, -96, pMax = true, antennaPort1 = true, neighCellConfig = "00", deltaFR10 = NOKIA_R10),
        Defaults(RanVendor.SAMSUNG, listOf(0, 3, 2, 2, 2), 2, -108, pMax = false, antennaPort1 = true, neighCellConfig = "01"),
        Defaults(RanVendor.ZTE, listOf(2, 3, 1, 2, 2), 2, -100, pMax = true, antennaPort1 = true, neighCellConfig = "01"),
        Defaults(RanVendor.RAKUTEN, listOf(2, 1, 0, 0, 2), 2, -104, pMax = true, antennaPort1 = true, neighCellConfig = "01"),
        Defaults(RanVendor.BULAT, listOf(2, 3, 0, 0, 0), 2, -108, pMax = false, antennaPort1 = false, neighCellConfig = "01"),
    )

    /** The vendor's deltaFList-PUCCH; Ericsson's list with Nokia's Release 10 offsets is Nokia's. */
    private fun Defaults.sameDeltaF(clues: VendorClues): Boolean =
        if (clues.deltaF == ERICSSON_DELTA_F && clues.deltaFR10 == NOKIA_R10) vendor == RanVendor.NOKIA else clues.deltaF == deltaF

    /** Each vendor's score for [clues]. */
    fun scores(clues: VendorClues): Map<RanVendor, Int> = DEFAULTS.associate { d ->
        d.vendor to listOf(
            (if (d.sameDeltaF(clues)) 3 else 0),
            (if (clues.deltaFR10 != null && clues.deltaFR10 == d.deltaFR10) 1 else 0),
            (if (clues.rampingStep == d.rampingStep) 1 else 0),
            (if (clues.targetPower == d.targetPower) 1 else 0),
            (if (clues.pMax == d.pMax) 1 else 0),
            (if (clues.antennaPort1 == d.antennaPort1) 1 else 0),
            (if (clues.neighCellConfig == d.neighCellConfig) 1 else 0),
        ).sum()
    }

    /** The likely vendor; null if none stands out or no SIB2/SIB3 was seen. */
    fun of(clues: VendorClues): RanVendor? {
        if (!clues.broadcastSeen) return null
        val ranked = scores(clues).entries.sortedByDescending { it.value }
        val best = ranked[0]
        return best.key.takeIf { best.value >= MIN_POINTS && best.value - ranked[1].value >= MIN_LEAD }
    }

    private const val MIN_POINTS = 4
    private const val MIN_LEAD = 2
}

/**
 * NR counterpart of [VendorClues]: SIB1 values set by vendor defaults (random access target power, ramping, attempts,
 * SSB RSRP threshold; PUCCH nominal power; connection timers). No vendor or study lists these per vendor, so the
 * defaults are values seen on cells whose vendor is known otherwise. Null where SIB1 omits the value.
 */
data class NrVendorClues(
    val targetPower: Int? = null,
    val rampingStep: Int? = null,
    val transMax: Int? = null,
    /** rsrp-ThresholdSSB, the RSRP index (0–127). */
    val ssbThreshold: Int? = null,
    val pucchP0: Int? = null,
    val t300: Int? = null,
    val t301: Int? = null,
    val t311: Int? = null,
    val t319: Int? = null,
) {
    val broadcastSeen: Boolean get() = targetPower != null || t300 != null
}

/**
 * Guesses an NR cell's vendor from SIB1: a point per value matching a vendor's default; the top vendor needs at least
 * [MIN_POINTS] of nine and a lead of [MIN_LEAD]. Defaults come from logs where the vendor was known otherwise:
 * - Huawei: Telekom.de and Vodafone.de SA, whose LTE cells read as Huawei ([VendorGuess]); both operators share all
 *   nine values, only operator-set fields (p-Max, PRACH configuration) differ.
 * - Samsung: Verizon SA, n77 / n5; Verizon's network is known to be Samsung.
 * - Ericsson: Vodafone.de SA in a town with Ericsson radios (one gNB). Ramping, attempts, SSB threshold and t300 match
 *   Huawei, so the other five values tell them apart; -110 dBm and 4 dB are also Ericsson's LTE defaults.
 * - Rakuten: 1&1 SA (one cell). 1&1's Open RAN uses NEC radios, but the CU that builds SIB1 runs Rakuten Symphony
 *   (Altiostar) software (Light Reading 2022-08-11, Rakuten Symphony 2023-12-08).
 * - Nokia: O2.de SA n78 (three gNBs, identical values); the co-sited LTE eNB reads as Nokia, and O2's network there is
 *   Nokia. Ramping and t301 / t311 / t319 match Ericsson, so the other five values tell them apart.
 * Other vendors (ZTE, say) match none and stay unknown until their values are known.
 */
object NrVendorGuess {
    private class Defaults(val vendor: RanVendor, val clues: NrVendorClues)

    private val DEFAULTS = listOf(
        Defaults(RanVendor.HUAWEI, NrVendorClues(-100, 4, 10, 0, -100, 1000, 200, 10000, 1000)),
        Defaults(RanVendor.SAMSUNG, NrVendorClues(-110, 2, 20, 46, -110, 600, 2000, 5000, 600)),
        Defaults(RanVendor.ERICSSON, NrVendorClues(-110, 4, 10, 0, -114, 1000, 400, 3000, 400)),
        Defaults(RanVendor.RAKUTEN, NrVendorClues(-90, 2, 10, 11, -98, 1000, 1000, 3000, 2000)),
        Defaults(RanVendor.NOKIA, NrVendorClues(-104, 4, 20, 37, -90, 2000, 400, 3000, 400)),
    )

    private fun NrVendorClues.values() = listOf(targetPower, rampingStep, transMax, ssbThreshold, pucchP0, t300, t301, t311, t319)

    /** Each vendor's score for [clues]: one point per matching default (missing values score nothing). */
    fun scores(clues: NrVendorClues): Map<RanVendor, Int> = DEFAULTS.associate { d ->
        d.vendor to clues.values().zip(d.clues.values()).count { (seen, default) -> seen != null && seen == default }
    }

    /** The likely vendor; null if none stands out or no SIB1 was read. */
    fun of(clues: NrVendorClues): RanVendor? {
        if (!clues.broadcastSeen) return null
        val ranked = scores(clues).entries.sortedByDescending { it.value }
        val best = ranked[0]
        val next = ranked.getOrNull(1)?.value ?: 0
        return best.key.takeIf { best.value >= MIN_POINTS && best.value - next >= MIN_LEAD }
    }

    private const val MIN_POINTS = 6
    private const val MIN_LEAD = 3
}

/**
 * Vendor info for one eNB, or for an NR cell ([nr] holds its SIB1 clues and [clues] is empty): the clues and the
 * resulting guess.
 */
data class EnbVendor(val clues: VendorClues, val vendor: RanVendor?, val nr: NrVendorClues? = null) {
    /** True once any vendor-relevant broadcast was read; separates "not seen yet" from "unknown vendor". */
    val seen: Boolean get() = clues.broadcastSeen || nr?.broadcastSeen == true
}

/**
 * Collects [VendorClues] from the LTE broadcast per eNB (the vendor is the base station's; each of its cells adds what
 * it broadcasts). SIB1 names the cell (PLMN, cellIdentity); System Information messages after it on the same SIM are
 * that cell's (the phone reads them right after SIB1 when camping), if within [SI_AFTER_SIB1_MS] and, where the log
 * names the cell, on the same one (Shannon logs name none).
 *
 * NR clues ([NrVendorClues]) all come in one SIB1: broadcast, or delivered in a handover (RRC Reconfiguration's
 * dedicatedSIB1-Delivery); the newest per [nrKey] wins.
 */
class VendorTracker(private val decode: (L3Message) -> AsnNode?) {
    private class Camped(val keys: List<String>, val at: Long, val arfcn: Int?, val pci: Int?)

    private val enbs = HashMap<String, VendorClues>()
    private val gnbs = HashMap<String, NrVendorClues>()
    private val camped = HashMap<Int, Camped>()

    /** True if [message] changed anything. */
    @Synchronized
    fun on(message: L3Message): Boolean {
        if (message.layer == L3Layer.NR_RRC && message.uplink != true) return nr(message)
        if (message.layer != L3Layer.LTE_RRC || message.uplink == true) return false
        val slot = message.sim - 1
        return when (message.name) {
            "System Information Block Type 1" -> {
                val sib1 = decode(message)?.find("systemInformationBlockType1") ?: return false
                val access = sib1.child("cellAccessRelatedInfo") ?: return false
                val enb = access.child("cellIdentity")?.value?.let(::bits)?.shr(8) ?: return false
                val keys = access.child("plmn-IdentityList")?.children.orEmpty().mapNotNull { entry ->
                    val plmn = entry.child("plmn-Identity") ?: return@mapNotNull null
                    // A later entry without an MCC uses the first entry's (TS 36.331, PLMN-Identity mcc).
                    val mcc = digits(plmn.child("mcc")) ?: access.child("plmn-IdentityList")?.children?.firstOrNull()?.child("plmn-Identity")?.child("mcc")?.let(::digits)
                    val mnc = digits(plmn.child("mnc"))
                    if (mcc != null && mnc != null) key(mcc, mnc, enb) else null
                }
                if (keys.isEmpty()) return false
                camped[slot] = Camped(keys, message.at, message.arfcn, message.pci)
                update(keys) { it.copy(pMax = sib1.child("p-Max") != null) }
            }
            "System Information" -> {
                val cell = camped[slot] ?: return false
                if (message.at - cell.at > SI_AFTER_SIB1_MS) return false
                if (cell.arfcn != null && message.arfcn != null && (cell.arfcn != message.arfcn || cell.pci != message.pci)) return false
                val tree = decode(message) ?: return false
                val sib2 = tree.find("sib2")
                val reselection = tree.find("sib3")?.child("intraFreqCellReselectionInfo")
                if (sib2 == null && reselection == null) return false
                update(cell.keys) { known ->
                    var clues = known
                    if (sib2 != null) {
                        val ramping = sib2.find("powerRampingParameters")
                        val r10 = sib2.find("uplinkPowerControlCommon-v1020")
                        fun offset(of: AsnNode?, format: String) = of?.child("deltaF-PUCCH-Format$format")?.value?.removePrefix("deltaF")?.toIntOrNull()
                        clues = clues.copy(
                            deltaF = sib2.find("deltaFList-PUCCH")?.let { list ->
                                listOf("1", "1b", "2", "2a", "2b").map { f -> offset(list, f) ?: return@let null }
                            } ?: clues.deltaF,
                            deltaFR10 = listOfNotNull(offset(r10, "3-r10"), offset(r10, "1bCS-r10")).takeIf { it.size == 2 } ?: clues.deltaFR10,
                            rampingStep = ramping?.child("powerRampingStep")?.value?.removePrefix("dB")?.toIntOrNull() ?: clues.rampingStep,
                            targetPower = ramping?.child("preambleInitialReceivedTargetPower")?.value?.removePrefix("dBm")?.toIntOrNull() ?: clues.targetPower,
                        )
                    }
                    if (reselection != null) {
                        clues = clues.copy(
                            antennaPort1 = reselection.child("presenceAntennaPort1")?.value?.toBooleanStrictOrNull() ?: clues.antennaPort1,
                            neighCellConfig = reselection.child("neighCellConfig")?.value?.let(::bitString) ?: clues.neighCellConfig,
                        )
                    }
                    clues
                }
            }
            else -> false
        }
    }

    /** An NR SIB1, broadcast or delivered in a handover: its clues for each PLMN it lists. */
    private fun nr(message: L3Message): Boolean {
        val sib1 = when (message.name) {
            "SIB1" -> decode(message)
            "RRC Reconfiguration" -> decode(message)?.find("dedicatedSIB1-Delivery")
            else -> null
        } ?: return false
        val keys = NciSplit.ofSib1(sib1).mapNotNull { id ->
            val nci = id.nci ?: return@mapNotNull null
            nrKey(id.mcc.toIntOrNull() ?: return@mapNotNull null, id.mnc.toIntOrNull() ?: return@mapNotNull null, nci)
        }
        if (keys.isEmpty()) return false
        // The initial uplink BWP's RACH config comes first (a RedCap one may follow); SetupRelease adds a "setup" node.
        val rach = sib1.find("rach-ConfigCommon")
        val generic = rach?.find("rach-ConfigGeneric")
        val timers = sib1.find("ue-TimersAndConstants")
        fun AsnNode?.number(name: String, unit: String = ""): Int? = this?.find(name)?.value?.removePrefix(unit)?.toIntOrNull()
        val clues = NrVendorClues(
            targetPower = generic.number("preambleReceivedTargetPower"),
            rampingStep = generic.number("powerRampingStep", "dB"),
            transMax = generic.number("preambleTransMax", "n"),
            ssbThreshold = rach.number("rsrp-ThresholdSSB"),
            pucchP0 = sib1.find("pucch-ConfigCommon")?.find("p0-nominal")?.value?.toIntOrNull(),
            t300 = timers.number("t300", "ms"),
            t301 = timers.number("t301", "ms"),
            t311 = timers.number("t311", "ms"),
            t319 = timers.number("t319", "ms"),
        )
        if (!clues.broadcastSeen) return false
        var changed = false
        for (key in keys) {
            if (gnbs[key] == clues) continue
            if (key !in gnbs && gnbs.size >= KEPT) gnbs.clear()
            gnbs[key] = clues
            changed = true
        }
        return changed
    }

    /** Current state by [key] and [nrKey]. */
    @Synchronized
    fun snapshot(): Map<String, EnbVendor> =
        enbs.mapValues { (_, clues) -> EnbVendor(clues, VendorGuess.of(clues)) } +
            gnbs.mapValues { (_, nr) -> EnbVendor(VendorClues(), NrVendorGuess.of(nr), nr) }

    private fun update(keys: List<String>, change: (VendorClues) -> VendorClues): Boolean {
        var changed = false
        for (key in keys) {
            val before = enbs[key]
            if (before == null && enbs.size >= KEPT) enbs.clear()
            val after = change(before ?: VendorClues())
            if (after != before) {
                enbs[key] = after
                changed = true
            }
        }
        return changed
    }

    private fun digits(node: AsnNode?): Int? = node?.children?.takeIf { it.isNotEmpty() }?.joinToString("") { it.value.orEmpty() }?.toIntOrNull()

    /** A BIT STRING's bits as the decoder writes it ("'01'B" is "01"). */
    private fun bitString(value: String): String? = value.filter { it == '0' || it == '1' }.ifEmpty { null }

    private fun bits(value: String): Long? = bitString(value)?.toLongOrNull(2)

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    companion object {
        private const val KEPT = 2000
        const val SI_AFTER_SIB1_MS = 10_000L

        /** eNB key "262-3/20176" (MCC and MNC as numbers, so "03" and "3" match). */
        fun key(mcc: Int, mnc: Int, enb: Long): String = "$mcc-$mnc/$enb"

        /**
         * NR key "311-480/nr/12345": the NCI's top 22 bits, the shortest gNB ID length (TS 38.300). Cells of one gNB
         * share it whatever length the network uses, so one SIB1 covers sibling cells reached by handover without one.
         * With longer gNB IDs, adjacent gNB numbers share it too: neighbours, built by one vendor.
         */
        fun nrKey(mcc: Int, mnc: Int, nci: Long): String = "$mcc-$mnc/nr/${nci ushr (NciSplit.NCI_BITS - NciSplit.LENGTHS.first)}"

        /** The serving cell's [key] or [nrKey]; null if it lacks the PLMN or cell ID. */
        fun keyOf(cell: RadioCell): String? {
            if (cell.rat != Rat.LTE && cell.rat != Rat.NR) return null
            val mcc = cell.mcc?.toIntOrNull() ?: return null
            val mnc = cell.mnc?.toIntOrNull() ?: return null
            if (cell.rat == Rat.NR) return nrKey(mcc, mnc, cell.cellId ?: return null)
            return key(mcc, mnc, (cell.enb ?: return null).toLong())
        }
    }
}
