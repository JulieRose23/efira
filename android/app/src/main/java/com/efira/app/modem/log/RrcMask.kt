package com.efira.app.modem.log

import com.efira.app.modem.asn1.AsnFailure
import com.efira.app.modem.asn1.AsnTrace
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.RrcRules.Side
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import java.util.concurrent.ConcurrentHashMap

/**
 * Replaces the identities in an RRC message (LTE, NR, 3G) in its own bits ([Masking]), so it decodes as before: every
 * field keeps its width, only its value changes.
 *
 * Bit and octet strings are zeroed unless known to be radio configuration ([RrcRules]) or an identity with a stand-in.
 * Octets carrying a message of their own are walked the way the decoder reads them (NAS: [NasMask]), as are those the
 * schema says hold a type (CONTAINING: NR-DC's whole secondary cell group in "nr-SCG", an LTE SIB's later parts), and
 * zeroed where they don't decode. Numbers stay unless they are an identity, derive from one (scrambling and sequences
 * are often the PCI itself) or reveal a place or a time. Bits the schema has no field for are zeroed. A message that
 * doesn't decode to its end isn't walked at all and stays out.
 */
internal class RrcMask(private val decoder: MessageDecoder) {
    private val lte get() = decoder.lte
    private val nr get() = decoder.nr
    private val umts get() = decoder.umts

    private fun schema(side: Side) = when (side) {
        Side.LTE -> lte
        Side.NR -> nr
        Side.UMTS -> umts
    }

    /** Walks [message], its bits in [work]; false (nothing done) if it doesn't decode. */
    fun walk(message: L3Message, work: Work): Boolean {
        val side = when (message.layer) {
            L3Layer.LTE_RRC -> Side.LTE
            L3Layer.NR_RRC -> Side.NR
            L3Layer.UMTS_RRC -> Side.UMTS
            else -> return false
        }
        val bits = message.pdu.size * 8
        val type = if (side == Side.UMTS) {
            if (message.name == com.efira.app.modem.qc.L3.UMTS_EXTENSION_SIB || message.name.startsWith("SysInfoType (")) {
                decoder.umtsExtensionSibType(message.pdu) ?: return false
            } else {
                decoder.umtsType(message) ?: return false
            }
        } else {
            message.asnType
        }
        if (type != null) return go(side, type, work, 0, bits, message.uplink)
        // NR configuration of unnamed type: the first usual type that decodes the bytes exactly.
        return side == Side.NR && listOf("RadioBearerConfig", "CellGroupConfig", "RRCReconfiguration").any { nr.decodeExactly(it, message.pdu) != null && go(side, it, work, 0, bits, message.uplink) }
    }

    /** Walks [bits] bits from [from] as [side]'s [type]; false if they aren't one. Nothing changes until all decode. */
    private fun go(side: Side, type: String, work: Work, from: Int, bits: Int, uplink: Boolean?): Boolean {
        val fields = Fields()
        try {
            schema(side).trace(type, Octets.read(work.data, from, bits), fields)
        } catch (_: AsnFailure) {
            return false
        }
        // IMSI or IMEI digits, one field each (InitialUE-Identity, paging): reported whole once they end.
        val digits = StringBuilder()
        var next = -1
        for (field in fields.all) {
            val at = from + field.at
            val digit = field.kind == Kind.INTEGER && (field.name.startsWith("imsi") || field.name.startsWith("imei"))
            if (digits.isNotEmpty() && (!digit || field.at != next)) work.identity(digits.toString()).also { digits.setLength(0) }
            if (digit) {
                digits.append(field.value)
                next = field.at + field.bits
            }
            when (field.kind) {
                Kind.INTEGER -> {
                    if (field.name == "mcc" || field.name == "mnc") work.digit(field.name, field.value)
                    work.integer(RrcRules.integer(side, field.name, field.minimum, field.maximum, field.value), at, field.bits, field.minimum, field.value)
                }
                Kind.BITS, Kind.OCTETS -> {
                    // A fragmented string is walked joined; changes to its bits land in each fragment's place.
                    val (string, start) = field.places?.let { places -> Spread(work, IntArray(places.size) { from + places[it] }, field.sizes!!) to 0 } ?: (work to at)
                    if (field.kind == Kind.BITS) {
                        if (!block(side, field, string, start, uplink)) string.bits(RrcRules.bits(side, field.name, field.bits), start, field.bits)
                    } else if (!inside(side, type, field, string, start, uplink) && !held(side, field, string, start, uplink)) {
                        // Not a nested message (by name, or by the type the schema says it holds): the octets rule.
                        string.bits(RrcRules.octets(side, field.name, field.bits), start, field.bits)
                    }
                }
                // Padding the decoder added to fill the last octet: not part of the message.
                Kind.UNKNOWN -> work.nothing(at, minOf(field.bits, bits - field.at))
            }
        }
        if (digits.isNotEmpty()) work.identity(digits.toString())
        return true
    }

    /** Walks octets the schema says hold a type of the same schema (OCTET STRING CONTAINING) as that type. */
    private fun held(side: Side, field: Field, work: Work, at: Int, uplink: Boolean?): Boolean =
        field.holds != null && go(side, field.holds, work, at, field.bits, uplink)

    /** A whole 3G system information block, its type given by the sibling sib-Type. */
    private fun block(side: Side, field: Field, work: Work, at: Int, uplink: Boolean?): Boolean {
        if (side != Side.UMTS || field.name != "sib-Data-variable" && field.name != "sib-Data-fixed") return false
        val type = field.beside["sib-Type"]?.let(decoder::sibType) ?: return false
        return go(side, type, work, at, field.bits, uplink)
    }

    /** Walks octets that carry a message, as MessageDecoder reads them; false if they carry none it reads. */
    private fun inside(side: Side, type: String, field: Field, work: Work, at: Int, uplink: Boolean?): Boolean {
        val name = field.name
        val whole = field.written
        fun lte(root: String) = go(Side.LTE, root, work, at, field.bits, uplink)
        fun nr(root: String) = go(Side.NR, root, work, at, field.bits, uplink)
        fun nas(kind: NasMask.Kind) = NasMask.walk(Octets.read(work.data, at, field.bits), kind, uplink, work, at)
        if (side == Side.UMTS) return when (name) {
            // 2G/3G NAS, or the RR paging response.
            "nas-Message" -> nas(NasMask.Kind.GSM) || GsmMask.walkInside(work, at, field.bits, uplink)
            "ue-EUTRA-Capability" -> lte("UE-EUTRA-Capability")
            else -> false
        }
        val nrSide = side == Side.NR
        return when {
            !nrSide && name.startsWith("dedicatedInfoNAS") -> nas(NasMask.Kind.LTE)
            nrSide && name.startsWith("dedicatedNAS-Message") -> nas(NasMask.Kind.NR)
            !nrSide && name.startsWith("nr-SecondaryCellGroupConfig") -> nr("RRCReconfiguration")
            !nrSide && name.startsWith("nr-RadioBearerConfig") -> nr("RadioBearerConfig")
            nrSide && (name == "secondaryCellGroup" || name == "masterCellGroup") -> nr("CellGroupConfig")
            nrSide && name == "targetRAT-MessageContainer" && field.beside["targetRAT-Type"] == "eutra" -> lte("DL-DCCH-Message")
            name == "ueCapabilityRAT-Container" || name == "ue-CapabilityRAT-Container" -> when (field.beside["rat-Type"]) {
                "eutra" -> lte("UE-EUTRA-Capability")
                "nr" -> nr("UE-NR-Capability")
                "eutra-nr" -> nr("UE-MRDC-Capability")
                else -> false
            }
            name == "capabilityRequestFilter" -> when (field.beside["rat-Type"]) {
                "nr", "eutra-nr" -> nr("UE-CapabilityRequestFilterNR")
                "eutra" -> lte("UECapabilityEnquiry")
                else -> false
            }
            // An NR or LTE message carried over the other RAT's connection (EN-DC, NE-DC), or the NR-DC secondary
            // group's over the master's (ULInformationTransferMRDC's ul-DCCH-MessageNR).
            whole.length > 16 && whole[2] == '-' && whole.startsWith("DCCH-Message", 3) -> {
                val root = if (whole[0] == 'u') "UL-DCCH-Message" else "DL-DCCH-Message"
                if (whole.startsWith("NR", 15)) nr(root) else if (whole.startsWith("EUTRA", 15)) lte(root) else false
            }
            !nrSide && whole.length > 19 && whole.startsWith("scg-ConfigResponseNR") -> nr("RRCReconfigurationComplete")
            nrSide && name == "ue-CapabilityEnquiryExt" -> nr("UECapabilityEnquiry-v1560-IEs")
            !nrSide && whole.startsWith("requestedFreqBandsNR-MRDC") -> nr("FreqBandList")
            !nrSide && whole.startsWith("requestedCapabilityNR") -> nr("UE-CapabilityRequestFilterNR")
            !nrSide && whole.startsWith("requestedCapabilityCommon") -> nr("UE-CapabilityRequestFilterCommon")
            // Later-added parts of an LTE capability (v9a0 onwards): bands and features.
            !nrSide && name == "lateNonCriticalExtension" && type == "UE-EUTRA-Capability" -> lte("UE-EUTRA-Capability-v9a0-IEs")
            // UTRA system information container carried in LTE redirection.
            !nrSide && name.startsWith("utra-BCCH-Container") -> go(Side.UMTS, "System-Information-Container", work, at, field.bits, uplink)
            else -> false
        }
    }

    private enum class Kind { INTEGER, BITS, OCTETS, UNKNOWN }

    /**
     * [name]: the field's name without its release suffix ("-r15"), or the list's for an element; [written]: with it.
     * [beside]: enumerated choices made before it.
     */
    private class Field(
        val kind: Kind, val name: String, val written: String, val at: Int, val bits: Int,
        val minimum: Long? = null, val maximum: Long? = null, val value: Long = 0, val beside: Map<String, String> = emptyMap(),
        /** The type the schema says an OCTET STRING holds. */
        val holds: String? = null,
        /** A fragmented string: each fragment's bit offset in the message and length ([bits] is the total). */
        val places: IntArray? = null,
        val sizes: IntArray? = null,
    )

    private class Fields : AsnTrace {
        val all = ArrayList<Field>()
        private val inside = ArrayList<String>()
        private val chosen = HashMap<String, String>()

        override fun enter(name: String) {
            inside += name
        }

        override fun leave() {
            inside.removeAt(inside.lastIndex)
        }

        private fun owner(name: String) = if (name.startsWith("[")) inside.lastOrNull { !it.startsWith("[") } ?: name else name

        override fun integer(name: String, at: Int, bits: Int, minimum: Long?, maximum: Long?, value: Long) {
            val own = owner(name)
            all += Field(Kind.INTEGER, bare(own), own, at, bits, minimum, maximum, value)
        }

        override fun string(name: String, octets: Boolean, at: Int, bits: Int, holds: String?) {
            if (bits == 0) return
            all += string(name, octets, at, bits, holds, null, null)
        }

        override fun fragmented(name: String, octets: Boolean, places: IntArray, sizes: IntArray, holds: String?) {
            all += string(name, octets, places[0], sizes.sum(), holds, places, sizes)
        }

        private fun string(name: String, octets: Boolean, at: Int, bits: Int, holds: String?, places: IntArray?, sizes: IntArray?): Field {
            val own = owner(name)
            val beside = if (chosen.isNotEmpty() && (octets || own.startsWith("sib-Data"))) HashMap(chosen) else HashMap()
            // A 3G block segment is only a piece, not walked (MessageDecoder doesn't read it either): zeroed.
            if (own.startsWith("sib-Data") && inside.lastOrNull() in SEGMENTS) beside.remove("sib-Type")
            return Field(if (octets) Kind.OCTETS else Kind.BITS, bare(own), own, at, bits, beside = beside, holds = holds.takeIf { octets }, places = places, sizes = sizes)
        }

        override fun enumerated(name: String, value: String) {
            if (name == "rat-Type" || name == "targetRAT-Type" || name == "sib-Type") chosen[name] = value
        }

        override fun skipped(at: Int, bits: Int) {
            all += Field(Kind.UNKNOWN, "", "", at, bits)
        }
    }

    /**
     * A fragmented string ([places], [sizes]: each fragment's bits in [outer]) as one: changes to its bits are applied
     * where they are. A value split across a fragment boundary is zeroed on both sides.
     */
    private class Spread(private val outer: Work, private val places: IntArray, private val sizes: IntArray) : Work(joined(outer.data, places, sizes)) {
        override fun integer(rule: Rule, at: Int, bits: Int, minimum: Long?, value: Long) {
            val place = whole(at, bits)
            if (place >= 0) outer.integer(rule, place, bits, minimum, value) else if (rule != Rule.KEEP) split(Rule.ZERO, at, bits)
        }

        override fun bits(rule: Rule, at: Int, bits: Int) {
            val place = whole(at, bits)
            when {
                place >= 0 -> outer.bits(rule, place, bits)
                rule == Rule.KEEP || rule == Rule.ZERO -> split(rule, at, bits)
                else -> split(Rule.ZERO, at, bits)
            }
        }

        override fun digit(name: String, value: Long) = outer.digit(name, value)
        override fun identity(digits: String) = outer.identity(digits)
        override fun address(octets: ByteArray) = outer.address(octets)

        /** Offset in [outer] of [bits] from [at] when one fragment holds them all; else -1. */
        private fun whole(at: Int, bits: Int): Int {
            var start = 0
            for (index in places.indices) {
                val end = start + sizes[index]
                if (at < end) return if (at + bits <= end) places[index] + at - start else -1
                start = end
            }
            return -1
        }

        /** Applies [rule] to [bits] from [at], fragment by fragment. */
        private fun split(rule: Rule, at: Int, bits: Int) {
            var start = 0
            for (index in places.indices) {
                val end = start + sizes[index]
                val from = maxOf(at, start)
                val until = minOf(at + bits, end)
                if (from < until) outer.bits(rule, places[index] + from - start, until - from)
                start = end
            }
        }

        private companion object {
            /** The fragments' bits concatenated, the last octet zero-padded. */
            fun joined(data: ByteArray, places: IntArray, sizes: IntArray): ByteArray {
                val out = ByteArray((sizes.sum() + 7) / 8)
                var at = 0
                for (index in places.indices) {
                    for (bit in 0 until sizes[index]) Octets.put(out, at + bit, 1, Octets.get(data, places[index] + bit, 1))
                    at += sizes[index]
                }
                return out
            }
        }
    }

    internal companion object {
        /** Release suffix of a field name: "cellIdentity-r15", "ac-BarringConfig-v1250". */
        private val RELEASE = Regex("-[rv]\\d+$")

        private val bare = ConcurrentHashMap<String, String>()

        /** Segments of a 3G block too long for one BCH message (TS 25.331 SystemInformation-BCH). */
        private val SEGMENTS = setOf("firstSegment", "subsequentSegment", "lastSegmentShort", "lastSegment")

        fun bare(name: String): String = bare.getOrPut(name) { name.replace(RELEASE, "") }
    }
}
