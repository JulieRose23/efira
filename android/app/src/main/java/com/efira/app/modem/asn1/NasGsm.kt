package com.efira.app.modem.asn1

import com.efira.app.modem.asn1.NasLte.Element
import com.efira.app.modem.asn1.NasLte.Form
import com.efira.app.modem.asn1.NasLte.Halves
import com.efira.app.modem.asn1.NasLte.Message
import com.efira.app.modem.asn1.NasLte.PROTOCOL_ERRORS
import com.efira.app.modem.asn1.NasLte.body
import com.efira.app.modem.asn1.NasLte.cause
import com.efira.app.modem.asn1.NasLte.half
import com.efira.app.modem.asn1.NasLte.ipv4
import com.efira.app.modem.asn1.NasLte.leaf
import com.efira.app.modem.asn1.NasLte.plmn
import com.efira.app.modem.asn1.NasLte.rate
import com.efira.app.modem.asn1.NasLte.raw
import com.efira.app.modem.asn1.NasLte.u8
import com.efira.app.modem.qc.L3

/**
 * 2G/3G NAS (TS 24.008) decoder using NasLte's tables, walker and values: GMM, SM, MM and CC, each message's mandatory
 * IEs in spec order, then optional IEs by IEI. For SMS (TS 24.011) the CP and RP headers and the TPDU (TS 23.040) are
 * decoded; for supplementary services (TS 24.080) only the header. Unknown messages or IEs are shown as bytes and
 * never stop the rest.
 */
internal object NasGsm {
    // ── Values ────────────────────────────────────────────────────────────

    private fun named(names: Map<Int, String>, value: Int): String = names[value]?.let { "$value ($it)" } ?: value.toString()

    private fun supported(set: Boolean) = if (set) "supported" else "not supported"

    private fun available(set: Boolean) = if (set) "available" else "not available"

    /** A half octet with a 3-bit value and a flag in bit 4; the flag is appended when set. */
    private fun flagged(names: List<String>, flag: String): (Int) -> String = { value -> half(names)(value and 0x07) + if (value and 0x08 != 0) ", $flag" else "" }

    /** Ciphering key sequence number (§10.5.1.2): 7 means no key available. */
    private val keySequence: (Int) -> String = { value -> if (value and 0x07 == 7) "7 (no key available)" else (value and 0x07).toString() }
    private val forceToStandby = half(listOf("not indicated", "indicated"))
    private val radioPriority = half(listOf("", "highest", "", "", "lowest"))
    private val identityType = half(listOf("", "IMSI", "IMEI", "IMEISV", "TMSI", "P-TMSI, RAI and P-TMSI signature"))

    /** Network feature support (§10.5.5.23): one bit per feature the network offers in this routing area. */
    private val networkFeatures: (Int) -> String = { value ->
        listOfNotNull(
            "LCS-MOLR via PS".takeIf { value and 0x08 != 0 }, "MBMS".takeIf { value and 0x04 != 0 },
            "IMS voice over PS".takeIf { value and 0x02 != 0 }, "emergency bearer services".takeIf { value and 0x01 != 0 },
        ).joinToString(", ").ifEmpty { "none" }
    }

    /** Mobile identity (§10.5.1.4) via NasLte; type 0 means no identity. */
    private fun identity(name: String, b: ByteArray): AsnNode =
        if (b.isNotEmpty() && u8(b, 0) and 0x07 == 0) leaf(name, "no identity") else NasLte.mobileIdentity(name, b)

    /** Routing area identification (§10.5.5.15): the five LAI octets, then the RAC. */
    private fun rai(name: String, b: ByteArray): AsnNode =
        if (b.size < 6) raw(name, b) else leaf(name, "${plmn(b, 0)} LAC ${(u8(b, 3) shl 8) or u8(b, 4)} RAC ${u8(b, 5)}")

    /** DRX parameter (§10.5.5.6): split paging cycle code, then cycle coefficient, split on CCCH, non-DRX timer. */
    internal fun drx(name: String, b: ByteArray): AsnNode {
        val second = u8(b, 1)
        val coefficient = second shr 4
        val timer = second and 0x07
        return AsnNode(
            name, null,
            listOf(
                leaf("splitPgCycleCode", u8(b, 0).toString()),
                leaf("drxCycleLengthCoefficient", when (coefficient) {
                    0 -> "0 (not specified)"
                    in 6..9 -> "$coefficient (T = ${1 shl (coefficient - 1)})"
                    else -> coefficient.toString()
                }),
                leaf("splitOnCcch", supported(second and 0x08 != 0)),
                leaf("nonDrxTimer", if (timer == 0) "no non-DRX mode" else "max ${1 shl (timer - 1)} s"),
            ),
        )
    }

    /** PDP context status and uplink data status (§10.5.7.1, §10.5.7.7): one bit per NSAPI, 0…7 in the first octet. */
    private fun contexts(name: String, b: ByteArray): AsnNode {
        val active = (0..15).filter { u8(b, it / 8) and (1 shl (it % 8)) != 0 }
        return leaf(name, if (active.isEmpty()) "none" else active.joinToString(", ") { "NSAPI $it" })
    }

    private fun classmark1(name: String, b: ByteArray) = AsnNode(name, null, NasCapabilities.classmarkHead(u8(b, 0)))

    private fun nsapi(name: String, b: ByteArray) = leaf(name, (u8(b, 0) and 0x0F).toString())

    /** LLC SAPI (§10.5.6.9): 3, 5, 9 or 11; 0 if not assigned. */
    internal fun sapi(name: String, b: ByteArray) = leaf(name, (u8(b, 0) and 0x0F).let { if (it == 0) "0 (not assigned)" else it.toString() })

    private val RELIABILITY = listOf("subscribed", "acknowledged GTP, LLC and RLC", "acknowledged LLC and RLC", "acknowledged RLC", "unacknowledged, protected data", "unacknowledged, unprotected data")
    private val MEAN_THROUGHPUT = listOf(100, 200, 500, 1_000, 2_000, 5_000, 10_000, 20_000, 50_000, 100_000, 200_000, 500_000, 1_000_000, 2_000_000, 5_000_000, 10_000_000, 20_000_000, 50_000_000)
    private val RESIDUAL_BER = listOf("subscribed", "5e-2", "1e-2", "5e-3", "4e-3", "1e-3", "1e-4", "1e-5", "1e-6", "6e-8")
    private val SDU_ERROR_RATIO = listOf("subscribed", "1e-2", "7e-3", "1e-3", "1e-4", "1e-5", "1e-6", "1e-1")

    /**
     * A bit rate from its octet and two range extensions (§10.5.6.5): up to 8640 kbit/s in the first, 256 Mbit/s with
     * the second, 10 Gbit/s with the third. 0 in the first means subscribed rate, 255 means 0 kbit/s.
     */
    private fun bitRate(base: Int, extended: Int, extended2: Int): String = when {
        extended2 in 1..61 -> rate(256_000L + extended2 * 4_000L)
        extended2 in 62..161 -> rate(500_000L + (extended2 - 61) * 10_000L)
        extended2 in 162..246 -> rate(1_500_000L + (extended2 - 161) * 100_000L)
        extended in 1..74 -> rate(8_600L + extended * 100L)
        extended in 75..186 -> rate(16_000L + (extended - 74) * 1_000L)
        extended in 187..250 -> rate(128_000L + (extended - 186) * 2_000L)
        base == 0 -> "subscribed"
        base in 1..63 -> rate(base.toLong())
        base in 64..127 -> rate(64L + (base - 64) * 8L)
        base in 128..254 -> rate(576L + (base - 128) * 64L)
        else -> rate(0)
    }

    /** AUTN (§10.5.3.1.1): SQN ⊕ AK, AMF, MAC; any other length stays raw. */
    internal fun autn(name: String, b: ByteArray): AsnNode = if (b.size != 16) raw(name, b) else AsnNode(
        name, null,
        listOf(leaf("sqnXorAk", AsnSchema.hex(b.copyOfRange(0, 6))), leaf("amf", AsnSchema.hex(b.copyOfRange(6, 8))), leaf("mac", AsnSchema.hex(b.copyOfRange(8, 16)))),
    )

    /** AUTS (§10.5.3.2.2): SQN_MS ⊕ AK and MAC-S, sent on a sequence number mismatch. */
    internal fun auts(name: String, b: ByteArray): AsnNode = if (b.size != 14) raw(name, b) else AsnNode(
        name, null,
        listOf(leaf("sqnMsXorAk", AsnSchema.hex(b.copyOfRange(0, 6))), leaf("macS", AsnSchema.hex(b.copyOfRange(6, 14)))),
    )

    /**
     * Call control capabilities (§10.5.4.5a): DTMF, prolonged clearing, network-initiated in-call modification,
     * multimedia CAT; max bearers and speech bearers (one if not given).
     */
    private fun callControlCapabilities(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return raw(name, b)
        val first = u8(b, 0)
        fun support(bit: Int) = if (first and bit != 0) "supported" else "not supported"
        val parts = arrayListOf(
            leaf("maximumNumberOfSupportedBearers", (first shr 4).coerceAtLeast(1).toString()), leaf("multimediaCat", support(0x08)),
            leaf("enhancedNetworkInitiatedInCallModification", support(0x04)), leaf("prolongedClearingProcedure", support(0x02)), leaf("dtmf", support(0x01)),
        )
        if (b.size > 1) parts += leaf("maximumNumberOfSpeechBearers", (u8(b, 1) and 0x0F).toString())
        return AsnNode(name, null, parts)
    }

    /**
     * Traffic flow template (§10.5.6.12) of a 2G/3G context, an LTE bearer, or the LTE bearer a 5G session maps to: the
     * operation, the packet filters (direction, ID, precedence, match components shared with 5G QoS rules in NasNr) and
     * optional parameters (authorization token, media flow, filters they apply to). Unparseable TFTs stay bytes.
     */
    internal fun trafficFlowTemplate(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return raw(name, b)
        val head = u8(b, 0)
        val operation = head shr 5
        val parts = arrayListOf(leaf("operation", TFT_OPERATIONS[operation]))
        val filters = ArrayList<AsnNode>()
        var at = 1
        repeat(head and 0x0F) {
            // "Delete packet filters" lists only IDs; other operations give full filters.
            if (operation == 5) {
                if (at >= b.size) return raw(name, b)
                filters += leaf("[${filters.size}]", "identifier ${u8(b, at) and 0x0F}")
                at++
            } else {
                if (at + 3 > b.size) return raw(name, b)
                val octet = u8(b, at)
                val length = u8(b, at + 2)
                if (at + 3 + length > b.size) return raw(name, b)
                val filter = arrayListOf(
                    leaf("direction", TFT_DIRECTIONS[(octet shr 4) and 3]), leaf("identifier", (octet and 0x0F).toString()), leaf("precedence", u8(b, at + 1).toString()),
                )
                filter += NasNr.components(b.copyOfRange(at + 3, at + 3 + length))
                filters += AsnNode("[${filters.size}]", null, filter)
                at += 3 + length
            }
        }
        if (filters.isNotEmpty()) parts += AsnNode("packetFilters", null, filters)
        if (head and 0x10 != 0) {
            val parameters = ArrayList<AsnNode>()
            while (at + 2 <= b.size && at + 2 + u8(b, at + 1) <= b.size) {
                val id = u8(b, at)
                val v = b.copyOfRange(at + 2, at + 2 + u8(b, at + 1))
                parameters += when {
                    id == 1 -> leaf("authorizationToken", AsnSchema.hex(v))
                    id == 2 && v.size == 4 -> leaf("flowIdentifier", "media component ${(u8(v, 0) shl 8) or u8(v, 1)}, IP flow ${(u8(v, 2) shl 8) or u8(v, 3)}")
                    id == 3 -> leaf("packetFilterIdentifiers", v.joinToString(", ") { (it.toInt() and 0x0F).toString() })
                    else -> leaf("parameter 0x%02x".format(id), AsnSchema.hex(v))
                }
                at += 2 + v.size
            }
            parts += AsnNode("parameters", null, parameters)
        }
        if (at < b.size) parts += leaf("more", AsnSchema.hex(b.copyOfRange(at, b.size)))
        return AsnNode(name, null, parts)
    }

    private val TFT_OPERATIONS = listOf(
        "ignore this IE", "create new TFT", "delete existing TFT", "add packet filters to existing TFT", "replace packet filters in existing TFT",
        "delete packet filters from existing TFT", "no TFT operation", "7",
    )
    private val TFT_DIRECTIONS = listOf("pre-Rel-7 TFT filter", "downlink only", "uplink only", "bidirectional")

    /**
     * QoS (§10.5.6.5): R97 classes in the first three octets, R99 attributes from the fourth, as many as sent. Bit rate
     * extension octets come last: DL then UL, maximum first.
     */
    internal fun qos(name: String, b: ByteArray): AsnNode {
        if (b.size < 3) return raw(name, b)
        val parts = ArrayList<AsnNode>()
        val peak = u8(b, 1) shr 4
        val mean = u8(b, 2) and 0x1F
        parts += leaf("delayClass", half(listOf("subscribed", "", "", "", "best effort"))((u8(b, 0) shr 3) and 0x07))
        parts += leaf("reliabilityClass", half(RELIABILITY)(u8(b, 0) and 0x07))
        parts += leaf("peakThroughput", if (peak in 1..9) "$peak (up to ${1000 shl (peak - 1)} octet/s)" else half(listOf("subscribed"))(peak))
        parts += leaf("precedenceClass", half(listOf("subscribed", "high priority", "normal priority", "low priority"))(u8(b, 1) and 0x07))
        parts += leaf("meanThroughput", when (mean) {
            0 -> "0 (subscribed)"
            in 1..18 -> "$mean (${MEAN_THROUGHPUT[mean - 1]} octet/h)"
            31 -> "31 (best effort)"
            else -> mean.toString()
        })
        if (b.size > 3) {
            parts += leaf("trafficClass", half(listOf("subscribed", "conversational", "streaming", "interactive", "background"))(u8(b, 3) shr 5))
            parts += leaf("deliveryOrder", half(listOf("subscribed", "with delivery order", "without delivery order"))((u8(b, 3) shr 3) and 0x03))
            parts += leaf("deliveryOfErroneousSdus", half(listOf("subscribed", "no detect", "delivered", "not delivered"))(u8(b, 3) and 0x07))
        }
        if (b.size > 4) {
            parts += leaf("maximumSduSize", when (val size = u8(b, 4)) {
                0 -> "subscribed"
                in 1..150 -> "${size * 10} octets"
                151 -> "1502 octets"
                152 -> "1510 octets"
                153 -> "1520 octets"
                else -> size.toString()
            })
        }
        if (b.size > 5) parts += leaf("maximumBitRateUplink", bitRate(u8(b, 5), u8(b, 14), u8(b, 18)))
        if (b.size > 6) parts += leaf("maximumBitRateDownlink", bitRate(u8(b, 6), u8(b, 12), u8(b, 16)))
        if (b.size > 7) {
            parts += leaf("residualBer", half(RESIDUAL_BER)(u8(b, 7) shr 4))
            parts += leaf("sduErrorRatio", half(SDU_ERROR_RATIO)(u8(b, 7) and 0x0F))
        }
        if (b.size > 8) {
            parts += leaf("transferDelay", when (val delay = u8(b, 8) shr 2) {
                0 -> "subscribed"
                in 1..15 -> "${delay * 10} ms"
                in 16..31 -> "${200 + (delay - 16) * 50} ms"
                in 32..62 -> "${1000 + (delay - 32) * 100} ms"
                else -> delay.toString()
            })
            parts += leaf("trafficHandlingPriority", half(listOf("subscribed"))(u8(b, 8) and 0x03))
        }
        if (b.size > 9) parts += leaf("guaranteedBitRateUplink", bitRate(u8(b, 9), u8(b, 15), u8(b, 19)))
        if (b.size > 10) parts += leaf("guaranteedBitRateDownlink", bitRate(u8(b, 10), u8(b, 13), u8(b, 17)))
        if (b.size > 11) {
            parts += leaf("signallingIndication", if (u8(b, 11) and 0x10 != 0) "optimised for signalling" else "not optimised for signalling")
            parts += leaf("sourceStatisticsDescriptor", half(listOf("unknown", "speech"))(u8(b, 11) and 0x0F))
        }
        return AsnNode(name, null, parts)
    }

    /** IPv6 address text: 16-bit hex groups, the longest zero run as "::". */
    private fun ipv6(b: ByteArray, at: Int): String {
        val groups = List(8) { (u8(b, at + it * 2) shl 8) or u8(b, at + it * 2 + 1) }
        var start = -1
        var length = 1
        var index = 0
        while (index < 8) {
            var end = index
            while (end < 8 && groups[end] == 0) end++
            if (end - index > length) {
                start = index
                length = end - index
            }
            index = maxOf(end, index + 1)
        }
        val text = groups.map { it.toString(16) }
        return if (start < 0) text.joinToString(":") else text.subList(0, start).joinToString(":") + "::" + text.subList(start + length, 8).joinToString(":")
    }

    /**
     * PDP address (§10.5.6.4): type organisation and number, then the address if given (IPv4v6: IPv4 first). A dynamic
     * address request carries only the type.
     */
    private fun pdpAddress(name: String, b: ByteArray): AsnNode {
        if (b.size < 2) return raw(name, b)
        val organisation = u8(b, 0) and 0x0F
        val type = when {
            organisation == 0x0F -> "empty"
            organisation == 0 && u8(b, 1) == 0x01 -> "PPP"
            organisation == 1 && u8(b, 1) == 0x21 -> "IPv4"
            organisation == 1 && u8(b, 1) == 0x57 -> "IPv6"
            organisation == 1 && u8(b, 1) == 0x8D -> "IPv4v6"
            else -> return raw(name, b)
        }
        val address = b.copyOfRange(2, b.size)
        val parts = arrayListOf(leaf("type", type))
        when {
            type == "IPv4" && address.size == 4 -> parts += leaf("ipv4", ipv4(address, 0))
            type == "IPv6" && address.size == 16 -> parts += leaf("ipv6", ipv6(address, 0))
            type == "IPv4v6" && address.size == 20 -> {
                parts += leaf("ipv4", ipv4(address, 0))
                parts += leaf("ipv6", ipv6(address, 4))
            }
            address.isNotEmpty() -> parts += leaf("address", AsnSchema.hex(address))
        }
        return AsnNode(name, null, parts)
    }

    /** Linked TI (§10.5.6.7): the transaction of the context this one links to, encoded like a message's TI. */
    internal fun linkedTi(name: String, b: ByteArray): AsnNode {
        val value = (u8(b, 0) shr 4) and 0x07
        return leaf(name, "flag ${u8(b, 0) shr 7}, value ${if (value == 7 && b.size > 1) u8(b, 1) and 0x7F else value}")
    }

    internal fun packetFlow(name: String, b: ByteArray) = leaf(name, half(listOf("best effort", "signalling", "SMS", "TOM8"))(u8(b, 0) and 0x7F))

    private val CODING_STANDARDS = listOf("Q.931", "", "national", "GSM PLMN")
    private val LOCATIONS = listOf(
        "user", "private network serving the local user", "public network serving the local user", "transit network",
        "public network serving the remote user", "private network serving the remote user", "", "international network", "", "", "network beyond interworking point",
    )

    /** Cause (§10.5.4.11): coding standard and location, an optional recommendation octet, cause value, diagnostics. */
    private fun callCause(name: String, b: ByteArray): AsnNode {
        val at = if (u8(b, 0) and 0x80 == 0) 2 else 1
        if (b.size <= at) return raw(name, b)
        return AsnNode(
            name, null,
            listOfNotNull(
                leaf("codingStandard", half(CODING_STANDARDS)((u8(b, 0) shr 5) and 0x03)), leaf("location", half(LOCATIONS)(u8(b, 0) and 0x0F)),
                leaf("causeValue", named(CALL_CAUSES, u8(b, at) and 0x7F)),
                if (b.size > at + 1) leaf("diagnostics", AsnSchema.hex(b.copyOfRange(at + 1, b.size))) else null,
            ),
        )
    }

    /** Progress indicator (§10.5.4.21): coding standard and location as in a cause, then the progress description. */
    private fun progress(name: String, b: ByteArray): AsnNode =
        if (b.size < 2) raw(name, b) else AsnNode(
            name, null,
            listOf(
                leaf("codingStandard", half(CODING_STANDARDS)((u8(b, 0) shr 5) and 0x03)), leaf("location", half(LOCATIONS)(u8(b, 0) and 0x0F)),
                leaf("progressDescription", named(PROGRESS, u8(b, 1) and 0x7F)),
            ),
        )

    /**
     * A party number (§10.5.4.7, §10.5.4.9; also RP addresses, TS 24.011 §8.2.5): type of number and numbering plan,
     * presentation and screening if the extension bit says so, then BCD digits, low nibble first.
     */
    private fun bcdNumber(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "empty")
        val parts = arrayListOf(
            leaf("typeOfNumber", half(listOf("unknown", "international", "national", "network specific", "dedicated access"))((u8(b, 0) shr 4) and 0x07)),
            leaf("numberingPlan", half(listOf("unknown", "ISDN/telephony", "", "data", "telex", "", "", "", "national", "private"))(u8(b, 0) and 0x0F)),
        )
        var at = 1
        if (u8(b, 0) and 0x80 == 0 && b.size > 1) {
            parts += leaf("presentationIndicator", half(listOf("allowed", "restricted", "number not available"))((u8(b, 1) shr 5) and 0x03))
            parts += leaf("screeningIndicator", half(listOf("user-provided, not screened", "user-provided, verified and passed", "user-provided, verified and failed", "network provided"))(u8(b, 1) and 0x03))
            at = 2
        }
        parts += leaf("digits", buildString {
            for (index in at until b.size) {
                for (digit in listOf(u8(b, index) and 0x0F, u8(b, index) shr 4)) if (digit != 0x0F) append("0123456789*#abc"[digit])
            }
        })
        return AsnNode(name, null, parts)
    }

    /**
     * CN NAS system information in 3G SIB1 and some RRC messages (§10.5.1.12): the common part gives the LAC; the CS
     * part T3212 and the ATT flag; the PS part the RAC and network mode of operation.
     */
    internal fun commonSystemInformation(name: String, b: ByteArray): AsnNode =
        if (b.size < 2) raw(name, b)
        else AsnNode(name, null, listOfNotNull(leaf("lac", ((u8(b, 0) shl 8) or u8(b, 1)).toString()), if (b.size > 2) leaf("more", AsnSchema.hex(b.copyOfRange(2, b.size))) else null))

    /** [circuit]: CS domain (§10.5.1.12.2), else PS domain (§10.5.1.12.3). */
    internal fun domainSystemInformation(name: String, b: ByteArray, circuit: Boolean): AsnNode {
        if (b.size < 2) return raw(name, b)
        val parts = if (circuit) {
            val t3212 = u8(b, 0)
            listOf(
                leaf("t3212", if (t3212 == 0) "no periodic updating" else "${t3212 * 6} min"),
                leaf("att", if (u8(b, 1) and 1 != 0) "IMSI attach and detach allowed" else "IMSI attach and detach not allowed"),
            )
        } else {
            listOf(leaf("rac", u8(b, 0).toString()), leaf("networkModeOfOperation", if (u8(b, 1) and 1 != 0) "II" else "I"))
        }
        return AsnNode(name, null, if (b.size > 2) parts + leaf("more", AsnSchema.hex(b.copyOfRange(2, b.size))) else parts)
    }

    private val RELAY_TYPES = listOf("RP-DATA, MS to network", "RP-DATA, network to MS", "RP-ACK, MS to network", "RP-ACK, network to MS", "RP-ERROR, MS to network", "RP-ERROR, network to MS", "RP-SMMA, MS to network")

    /**
     * The RP message inside CP-DATA (TS 24.011 §7.3): type (which also gives the direction), message reference, then
     * its IEs, the TPDU decoded for that direction ([SmsTpdu]).
     */
    private fun relayMessage(name: String, b: ByteArray): AsnNode = relay(name, b, null)

    internal fun relay(name: String, b: ByteArray, trace: NasTrace?): AsnNode {
        if (b.size < 2) return raw(name, b)
        val type = u8(b, 0) and 0x07
        val parts = arrayListOf(leaf("rpMessageType", half(RELAY_TYPES)(type)), leaf("rpMessageReference", u8(b, 1).toString()))
        body(parts, b, 2, (if (type and 1 == 0) RELAY_FROM_PHONE else RELAY_TO_PHONE).getOrNull(type shr 1), trace)
        return AsnNode(name, null, parts)
    }

    // ── Causes and other value names ──────────────────────────────────────

    private val RETRY = (48..63).associateWith { "retry upon entry into a new cell" }

    /** §10.5.5.14. */
    private val GMM_CAUSES = mapOf(
        2 to "IMSI unknown in HLR", 3 to "illegal MS", 5 to "IMEI not accepted", 6 to "illegal ME", 7 to "GPRS services not allowed",
        8 to "GPRS services and non-GPRS services not allowed", 9 to "MS identity cannot be derived by the network", 10 to "implicitly detached",
        11 to "PLMN not allowed", 12 to "location area not allowed", 13 to "roaming not allowed in this location area",
        14 to "GPRS services not allowed in this PLMN", 15 to "no suitable cells in location area", 16 to "MSC temporarily not reachable",
        17 to "network failure", 20 to "MAC failure", 21 to "synch failure", 22 to "congestion", 23 to "GSM authentication unacceptable",
        25 to "not authorized for this CSG", 28 to "SMS provided via GPRS in this routing area", 40 to "no PDP context activated",
    ) + RETRY + PROTOCOL_ERRORS

    /** §10.5.6.6. */
    private val SM_CAUSES = mapOf(
        8 to "operator determined barring", 24 to "MBMS bearer capabilities insufficient for the service", 25 to "LLC or SNDCP failure",
        26 to "insufficient resources", 27 to "missing or unknown APN", 28 to "unknown PDP address or PDP type", 29 to "user authentication failed",
        30 to "activation rejected by GGSN, serving or PDN gateway", 31 to "activation rejected, unspecified", 32 to "service option not supported",
        33 to "requested service option not subscribed", 34 to "service option temporarily out of order", 35 to "NSAPI already used",
        36 to "regular deactivation", 37 to "QoS not accepted", 38 to "network failure", 39 to "reactivation requested", 40 to "feature not supported",
        41 to "semantic error in the TFT operation", 42 to "syntactical error in the TFT operation", 43 to "unknown PDP context",
        44 to "semantic errors in packet filters", 45 to "syntactical errors in packet filters", 46 to "PDP context without TFT already activated",
        47 to "multicast group membership time-out", 48 to "request rejected, BCM violation", 50 to "PDP type IPv4 only allowed",
        51 to "PDP type IPv6 only allowed", 52 to "single address bearers only allowed", 56 to "collision with network initiated request",
        57 to "PDP type IPv4v6 only allowed", 58 to "PDP type non IP only allowed", 60 to "bearer handling not supported",
        65 to "maximum number of PDP contexts reached", 66 to "requested APN not supported in current RAT and PLMN combination",
        81 to "invalid transaction identifier value", 112 to "APN restriction value incompatible with active PDP context",
        113 to "multiple accesses to a PDN connection not allowed",
    ) + PROTOCOL_ERRORS

    /** §10.5.3.6. */
    private val REJECT_CAUSES = mapOf(
        2 to "IMSI unknown in HLR", 3 to "illegal MS", 4 to "IMSI unknown in VLR", 5 to "IMEI not accepted", 6 to "illegal ME",
        11 to "PLMN not allowed", 12 to "location area not allowed", 13 to "roaming not allowed in this location area",
        15 to "no suitable cells in location area", 17 to "network failure", 20 to "MAC failure", 21 to "synch failure", 22 to "congestion",
        23 to "GSM authentication unacceptable", 25 to "not authorized for this CSG", 32 to "service option not supported",
        33 to "requested service option not subscribed", 34 to "service option temporarily out of order", 38 to "call cannot be identified",
    ) + RETRY + PROTOCOL_ERRORS

    /** Table 10.5.123: the Q.850 values used by mobile networks. */
    private val CALL_CAUSES = mapOf(
        1 to "unassigned number", 3 to "no route to destination", 6 to "channel unacceptable", 8 to "operator determined barring",
        16 to "normal call clearing", 17 to "user busy", 18 to "no user responding", 19 to "user alerting, no answer", 21 to "call rejected",
        22 to "number changed", 24 to "call rejected due to feature at the destination", 25 to "pre-emption", 26 to "non selected user clearing",
        27 to "destination out of order", 28 to "invalid number format", 29 to "facility rejected", 30 to "response to STATUS ENQUIRY",
        31 to "normal, unspecified", 34 to "no circuit/channel available", 38 to "network out of order", 41 to "temporary failure",
        42 to "switching equipment congestion", 43 to "access information discarded", 44 to "requested circuit/channel not available",
        47 to "resources unavailable, unspecified", 49 to "quality of service unavailable", 50 to "requested facility not subscribed",
        55 to "incoming calls barred within the CUG", 57 to "bearer capability not authorized", 58 to "bearer capability not presently available",
        63 to "service or option not available, unspecified", 65 to "bearer service not implemented", 68 to "ACM equal to or greater than ACMmax",
        69 to "requested facility not implemented", 70 to "only restricted digital information bearer capability is available",
        79 to "service or option not implemented, unspecified", 81 to "invalid transaction identifier value", 87 to "user not member of CUG",
        88 to "incompatible destination", 91 to "invalid transit network selection", 102 to "recovery on timer expiry", 127 to "interworking, unspecified",
    ) + PROTOCOL_ERRORS

    /** §10.5.4.21. */
    private val PROGRESS = mapOf(
        1 to "call is not end-to-end PLMN/ISDN", 2 to "destination address in non-PLMN/ISDN", 3 to "origination address in non-PLMN/ISDN",
        4 to "call has returned to the PLMN/ISDN", 8 to "in-band information or appropriate pattern now available", 32 to "call is end-to-end PLMN/ISDN", 64 to "queueing",
    )

    /** §10.5.4.6. */
    private val CALL_STATES = mapOf(
        0 to "null", 1 to "call initiated", 2 to "MM connection pending", 3 to "mobile originating call proceeding", 4 to "call delivered", 6 to "call present",
        7 to "call received", 8 to "connect request", 9 to "mobile terminating call confirmed", 10 to "active", 11 to "disconnect request",
        12 to "disconnect indication", 19 to "release request", 26 to "mobile originating modify", 27 to "mobile terminating modify", 28 to "connect indication",
    )

    /** §10.5.4.23. */
    private val SIGNALS = mapOf(
        0x00 to "dial tone on", 0x01 to "ring back tone on", 0x02 to "intercept tone on", 0x03 to "network congestion tone on", 0x04 to "busy tone on",
        0x05 to "confirm tone on", 0x06 to "answer tone on", 0x07 to "call waiting tone on", 0x08 to "off-hook warning tone on", 0x3F to "tones off", 0x4F to "alerting off",
    )

    /** TS 24.011 §8.1.4.2: CP causes. */
    private val CP_CAUSES = mapOf(17 to "network failure", 22 to "congestion", 81 to "invalid transaction identifier value") + PROTOCOL_ERRORS

    /** TS 24.011 §8.2.5.4: RP causes. */
    private val RP_CAUSES = mapOf(
        1 to "unassigned number", 8 to "operator determined barring", 10 to "call barred", 21 to "short message transfer rejected",
        22 to "memory capacity exceeded", 27 to "destination out of order", 28 to "unidentified subscriber", 29 to "facility rejected",
        30 to "unknown subscriber", 38 to "network out of order", 41 to "temporary failure", 42 to "congestion", 47 to "resources unavailable, unspecified",
        50 to "requested facility not subscribed", 69 to "requested facility not implemented", 81 to "invalid short message transfer reference value",
        127 to "interworking, unspecified",
    ) + PROTOCOL_ERRORS

    // ── Shared IEs ────────────────────────────────────────────────────────

    private val NOTHING = Message(emptyList())

    private val gmmCause = Element("gmmCause", Form.V, 1, cause(GMM_CAUSES))
    private val smCause = Element("smCause", Form.V, 1, cause(SM_CAUSES))
    private val rejectCause = Element("rejectCause", Form.V, 1, cause(REJECT_CAUSES))
    private val routingArea = Element("routingAreaIdentification", Form.V, 6, ::rai)
    private val locationArea = Element("locationAreaIdentification", Form.V, 5, NasLte::lai)
    private val mobileIdentity = Element("mobileIdentity", Form.LV, show = ::identity)
    private val firstClassmark = Element("mobileStationClassmark1", Form.V, 1, ::classmark1)
    private val ptmsiSignature = Element("ptmsiSignature", Form.TV, 4)
    private val periodicTimer = Element("periodicRaUpdateTimer", Form.V, 1, NasLte::timer)
    private val t3302 = Element("t3302Value", Form.TLV, show = NasLte::timer)
    private val t3346 = Element("t3346Value", Form.TLV, show = NasLte::timer)
    private val t3312Extended = Element("t3312ExtendedValue", Form.TLV, show = NasLte::timer3)
    private val t3324 = Element("t3324Value", Form.TLV, show = NasLte::timer)
    private val edrx = Element("extendedDrxParameters", Form.TLV)
    private val pdpContextStatus = Element("pdpContextStatus", Form.TLV, show = ::contexts)
    private val mbmsContextStatus = Element("mbmsContextStatus", Form.TLV)
    private val receiveNpduNumbers = Element("listOfReceiveNpduNumbers", Form.TLV)
    private val equivalentPlmns = Element("equivalentPlmns", Form.TLV, show = NasLte::plmnList)
    private val emergencyNumbers = Element("emergencyNumberList", Form.TLV, show = NasLte::emergencyNumbers)
    private val deviceProperties = Element("deviceProperties", Form.HALF)
    private val additionalUpdateParameters = Element("additionalUpdateParameters", Form.HALF)
    private val msNetworkFeatureSupport = Element("msNetworkFeatureSupport", Form.HALF)
    private val ptmsiType = Element("ptmsiType", Form.HALF, half = half(listOf("native P-TMSI", "mapped P-TMSI")))
    private val standbyAndSpare = Halves("forceToStandby", forceToStandby, null)
    private val keySequenceAndSpare = Halves("cipheringKeySequenceNumber", keySequence, null)

    /** Network information IEs, shared by GMM Information and MM Information (§9.4.19, §9.2.15a). */
    private val information = mapOf(
        0x43 to Element("fullNameForNetwork", Form.TLV, show = NasLte::networkName), 0x45 to Element("shortNameForNetwork", Form.TLV, show = NasLte::networkName),
        0x46 to Element("localTimeZone", Form.TV, 2, NasLte::timeZone), 0x47 to Element("universalTimeAndLocalTimeZone", Form.TV, 8, NasLte::timeAndZone),
        0x48 to Element("lsaIdentity", Form.TLV), 0x49 to Element("networkDaylightSavingTime", Form.TLV, show = NasLte::daylightSaving),
    )

    // ── GPRS mobility management (§9.4) ───────────────────────────────────

    /** MS self-description IEs, shared by attach and routing area update. */
    private val msOptions = mapOf(
        0x19 to Element("oldPtmsiSignature", Form.TV, 4), 0x17 to Element("requestedReadyTimerValue", Form.TV, 2, NasLte::timer),
        0x9 to Element("tmsiStatus", Form.HALF, half = half(listOf("no valid TMSI available", "valid TMSI available"))), 0x33 to Element("psLcsCapability", Form.TLV, show = NasCapabilities::psLcsCapability),
        0x11 to Element("mobileStationClassmark2", Form.TLV, show = NasCapabilities::classmark2), 0x20 to Element("mobileStationClassmark3", Form.TLV, show = NasCapabilities::classmark3),
        0x40 to Element("supportedCodecs", Form.TLV, show = NasCapabilities::supportedCodecs), 0x58 to Element("ueNetworkCapability", Form.TLV, show = NasLte::ueNetworkCapability),
        0x1A to Element("additionalMobileIdentity", Form.TLV, show = ::identity), 0x1B to Element("additionalOldRoutingAreaIdentification", Form.TLV, show = ::rai),
        0x5D to Element("voiceDomainPreference", Form.TLV, show = NasLte::voiceDomain), 0xD to deviceProperties, 0xE to ptmsiType, 0xC to msNetworkFeatureSupport,
        0x14 to Element("oldLocationAreaIdentification", Form.TLV, show = NasLte::lai), 0xF to Element("additionalUpdateType", Form.HALF),
        0x10 to Element("tmsiBasedNriContainer", Form.TLV, show = NasCapabilities::nriContainer), 0x6A to t3324, 0x39 to t3312Extended, 0x6E to edrx,
    )

    /** Network IEs in attach and RAU accepts. */
    private val networkOptions = mapOf(
        0x19 to ptmsiSignature, 0x17 to Element("negotiatedReadyTimerValue", Form.TV, 2, NasLte::timer), 0x18 to Element("allocatedPtmsi", Form.TLV, show = ::identity),
        0x23 to Element("msIdentity", Form.TLV, show = ::identity), 0x25 to Element("gmmCause", Form.TV, 2, cause(GMM_CAUSES)), 0x2A to t3302,
        0x8C to Element("cellNotification", Form.T), 0x4A to equivalentPlmns, 0xB to Element("networkFeatureSupport", Form.HALF, half = networkFeatures),
        0x34 to emergencyNumbers, 0xA to Element("requestedMsInformation", Form.HALF), 0x37 to Element("t3319Value", Form.TLV, show = NasLte::timer),
        0x38 to Element("t3323Value", Form.TLV, show = NasLte::timer), 0x39 to t3312Extended, 0x66 to Element("additionalNetworkFeatureSupport", Form.TLV),
        0x6A to t3324, 0x6E to edrx, 0xC to Element("userPlaneIntegrityIndicator", Form.HALF),
        0x31 to Element("replayedMsNetworkCapability", Form.TLV, show = NasCapabilities::msNetworkCapability), 0x33 to Element("replayedMsRadioAccessCapability", Form.TLV, show = NasCapabilities::msRadioAccessCapability),
    )

    /** Inter-RAT handover information the phone sends in the final message of an attach or update. */
    private val handoverInformation = mapOf(0x27 to Element("interRatHandoverInformation", Form.TLV), 0x2B to Element("eutranInterRatHandoverInformation", Form.TLV))

    private val GMM: Map<Int, Message> = mapOf(
        0x01 to Message(
            listOf(
                Element("msNetworkCapability", Form.LV, show = NasCapabilities::msNetworkCapability),
                Halves("attachType", flagged(listOf("", "GPRS attach", "GPRS attach while IMSI attached", "combined GPRS/IMSI attach", "emergency attach"), "follow-on request pending"), "gprsCipheringKeySequenceNumber", keySequence),
                Element("drxParameter", Form.V, 2, ::drx), mobileIdentity, Element("oldRoutingAreaIdentification", Form.V, 6, ::rai), Element("msRadioAccessCapability", Form.LV, show = NasCapabilities::msRadioAccessCapability),
            ),
            msOptions,
        ),
        0x02 to Message(
            listOf(
                Halves("attachResult", flagged(listOf("", "GPRS only attached", "", "combined GPRS/IMSI attached"), "no follow-on proceed"), "forceToStandby", forceToStandby),
                periodicTimer, Halves("radioPriorityForSms", radioPriority, "radioPriorityForTom8", radioPriority), routingArea,
            ),
            networkOptions,
        ),
        0x03 to Message(emptyList(), handoverInformation),
        0x04 to Message(listOf(gmmCause), mapOf(0x2A to t3302, 0x3A to t3346)),
        // Downlink: force to standby and a spare half. Uplink: the message ends after its type.
        0x06 to Message(listOf(standbyAndSpare)),
        0x08 to Message(
            listOf(
                Halves("updateType", flagged(listOf("RA updating", "combined RA/LA updating", "combined RA/LA updating with IMSI attach", "periodic updating"), "follow-on request pending"), "gprsCipheringKeySequenceNumber", keySequence),
                Element("oldRoutingAreaIdentification", Form.V, 6, ::rai), Element("msRadioAccessCapability", Form.LV, show = NasCapabilities::msRadioAccessCapability),
            ),
            msOptions + mapOf(
                0x27 to Element("drxParameter", Form.TV, 3, ::drx), 0x18 to Element("ptmsi", Form.TLV, show = ::identity),
                0x31 to Element("msNetworkCapability", Form.TLV, show = NasCapabilities::msNetworkCapability), 0x32 to pdpContextStatus, 0x35 to mbmsContextStatus,
            ),
        ),
        0x09 to Message(
            listOf(
                Halves("forceToStandby", forceToStandby, "updateResult", flagged(listOf("RA updated", "combined RA/LA updated", "", "", "RA updated and ISR activated", "combined RA/LA updated and ISR activated"), "no follow-on proceed")),
                periodicTimer, routingArea,
            ),
            networkOptions + mapOf(0x26 to receiveNpduNumbers, 0x32 to pdpContextStatus, 0x35 to mbmsContextStatus),
        ),
        0x0A to Message(emptyList(), handoverInformation + mapOf(0x26 to receiveNpduNumbers)),
        0x0B to Message(listOf(gmmCause, standbyAndSpare), mapOf(0x2A to t3302, 0x3A to t3346)),
        0x0C to Message(
            listOf(
                Halves("cipheringKeySequenceNumber", keySequence, "serviceType", half(listOf("signalling", "data", "paging response", "MBMS multicast service reception", "MBMS broadcast service reception"))),
                Element("ptmsi", Form.LV, show = ::identity),
            ),
            mapOf(0x32 to pdpContextStatus, 0x35 to mbmsContextStatus, 0x36 to Element("uplinkDataStatus", Form.TLV, show = ::contexts), 0xD to deviceProperties),
        ),
        0x0D to Message(emptyList(), mapOf(0x32 to pdpContextStatus, 0x35 to mbmsContextStatus)),
        0x0E to Message(listOf(gmmCause), mapOf(0x3A to t3346)),
        0x10 to Message(listOf(Element("allocatedPtmsi", Form.LV, show = ::identity), routingArea, standbyAndSpare), mapOf(0x19 to ptmsiSignature)),
        0x11 to NOTHING,
        0x12 to Message(
            listOf(
                Halves("cipheringAlgorithm", half(List(8) { "GEA/$it" }), "imeisvRequest", half(listOf("not requested", "requested"))),
                Halves("forceToStandby", forceToStandby, "acReferenceNumber"),
            ),
            mapOf(
                0x21 to Element("authenticationParameterRand", Form.TV, 17), 0x8 to Element("gprsCipheringKeySequenceNumber", Form.HALF, half = keySequence),
                0x28 to Element("authenticationParameterAutn", Form.TLV, show = ::autn), 0x31 to Element("replayedMsNetworkCapability", Form.TLV, show = NasCapabilities::msNetworkCapability),
                0x33 to Element("replayedMsRadioAccessCapability", Form.TLV, show = NasCapabilities::msRadioAccessCapability),
            ),
        ),
        0x13 to Message(
            listOf(Halves("acReferenceNumber", Int::toString, null)),
            mapOf(
                0x22 to Element("authenticationParameterSres", Form.TV, 5), 0x23 to Element("imeisv", Form.TLV, show = ::identity),
                0x29 to Element("authenticationResponseParameterExtension", Form.TLV),
            ),
        ),
        0x14 to NOTHING,
        0x1C to Message(listOf(gmmCause), mapOf(0x30 to Element("authenticationFailureParameter", Form.TLV, show = ::auts))),
        0x15 to Message(listOf(Halves("identityType", identityType, "forceToStandby", forceToStandby))),
        0x16 to Message(listOf(mobileIdentity)),
        0x20 to Message(listOf(gmmCause)),
        0x21 to Message(emptyList(), information),
    )

    /** Detach differs by direction (§9.4.5): the phone may identify itself, the network may give a cause. */
    private val DETACH_FROM_MS = Message(
        listOf(Halves("detachType", flagged(listOf("", "GPRS detach", "IMSI detach", "combined GPRS/IMSI detach"), "power switched off"), null)),
        mapOf(0x18 to Element("ptmsi", Form.TLV, show = ::identity), 0x19 to Element("ptmsiSignature", Form.TLV)),
    )
    private val DETACH_FROM_NETWORK = Message(
        listOf(Halves("detachType", half(listOf("", "re-attach required", "re-attach not required", "IMSI detach")), "forceToStandby", forceToStandby)),
        mapOf(0x25 to Element("gmmCause", Form.TV, 2, cause(GMM_CAUSES))),
    )

    // ── GPRS session management (§9.5) ────────────────────────────────────

    /**
     * Trailing IEs of nearly every SM message: uplink ([smUp]), downlink ([smDown]) or either ([smEither]); PCO
     * containers differ by direction (ConfigurationOptions).
     */
    private fun smOptions(uplink: Boolean?) = mapOf(
        0x27 to Element("protocolConfigurationOptions", Form.TLV, show = { name, b -> ConfigurationOptions.decode(name, b, uplink) }),
        0x33 to Element("nbifomContainer", Form.TLV),
        0x7B to Element("extendedProtocolConfigurationOptions", Form.TLVE, show = { name, b -> ConfigurationOptions.decode(name, b, uplink) }),
    )
    private val smUp = smOptions(uplink = true)
    private val smDown = smOptions(uplink = false)
    private val smEither = smOptions(uplink = null)

    /** Back-off timer after a reject, and whether a retry elsewhere is allowed. */
    private val backOff = mapOf(0x37 to Element("backOffTimerValue", Form.TLV, show = NasLte::timer3), 0x6B to Element("reAttemptIndicator", Form.TLV))

    private val accessPointName = Element("accessPointName", Form.TLV, show = NasLte::apn)
    private val packetFlowIdentifier = Element("packetFlowIdentifier", Form.TLV, show = ::packetFlow)
    private val trafficFlowTemplate = Element("trafficFlowTemplate", Form.TLV, show = ::trafficFlowTemplate)
    private val wlanOffload = Element("wlanOffloadIndication", Form.HALF)
    private val linkedTransaction = Element("linkedTi", Form.LV, show = ::linkedTi)
    private val priorityAndSpare = Halves("radioPriority", radioPriority, null)
    private val requestedNsapi = Element("requestedNsapi", Form.V, 1, ::nsapi)
    private val requestedLlcSapi = Element("requestedLlcSapi", Form.V, 1, ::sapi)
    private val negotiatedLlcSapi = Element("negotiatedLlcSapi", Form.V, 1, ::sapi)
    private val requestedQos = Element("requestedQos", Form.LV, show = ::qos)
    private val negotiatedQos = Element("negotiatedQos", Form.LV, show = ::qos)
    private val mbmsOptions = Element("mbmsProtocolConfigurationOptions", Form.TLV)

    private val SM: Map<Int, Message> = mapOf(
        0x41 to Message(
            listOf(requestedNsapi, requestedLlcSapi, requestedQos, Element("requestedPdpAddress", Form.LV, show = ::pdpAddress)),
            smUp + mapOf(0x28 to accessPointName, 0xA to Element("requestType", Form.HALF, half = half(listOf("", "initial request", "handover", "", "emergency"))), 0xC to deviceProperties),
        ),
        0x42 to Message(
            listOf(negotiatedLlcSapi, negotiatedQos, priorityAndSpare),
            smDown + mapOf(
                0x2B to Element("pdpAddress", Form.TLV, show = ::pdpAddress), 0x34 to packetFlowIdentifier, 0x39 to Element("smCause", Form.TLV, show = cause(SM_CAUSES)),
                0xB to Element("connectivityType", Form.HALF), 0xC to wlanOffload,
            ),
        ),
        0x43 to Message(listOf(smCause), smDown + backOff),
        0x44 to Message(listOf(Element("offeredPdpAddress", Form.LV, show = ::pdpAddress)), smDown + mapOf(0x28 to accessPointName)),
        0x45 to Message(listOf(smCause), smUp),
        0x46 to Message(
            listOf(smCause),
            smEither + mapOf(
                0x9 to Element("tearDownIndicator", Form.HALF, half = half(listOf("tear down not requested", "tear down requested"))), 0x35 to mbmsOptions,
                0x37 to Element("t3396Value", Form.TLV, show = NasLte::timer3), 0xC to wlanOffload,
            ),
        ),
        0x47 to Message(emptyList(), smEither + mapOf(0x35 to mbmsOptions)),
        // 0x48: network request, 0x49: phone response; 0x4A: phone request, 0x4B: network response.
        0x48 to Message(
            listOf(priorityAndSpare, requestedLlcSapi, Element("newQos", Form.LV, show = ::qos)),
            smDown + mapOf(0x2B to Element("pdpAddress", Form.TLV, show = ::pdpAddress), 0x34 to packetFlowIdentifier, 0x36 to trafficFlowTemplate, 0xC to wlanOffload),
        ),
        0x49 to Message(emptyList(), smUp),
        0x4A to Message(
            emptyList(),
            smUp + mapOf(
                0x32 to Element("requestedLlcSapi", Form.TV, 2, ::sapi), 0x30 to Element("requestedNewQos", Form.TLV, show = ::qos),
                0x31 to Element("newTrafficFlowTemplate", Form.TLV), 0xC to deviceProperties,
            ),
        ),
        0x4B to Message(
            emptyList(),
            smDown + mapOf(
                0x30 to Element("negotiatedQos", Form.TLV, show = ::qos), 0x32 to Element("negotiatedLlcSapi", Form.TV, 2, ::sapi),
                0x8 to Element("newRadioPriority", Form.HALF, half = radioPriority), 0x34 to packetFlowIdentifier, 0xC to wlanOffload,
            ),
        ),
        0x4C to Message(listOf(smCause), smDown + backOff),
        0x4D to Message(listOf(requestedNsapi, requestedLlcSapi, requestedQos, linkedTransaction), smUp + mapOf(0x36 to trafficFlowTemplate, 0xC to deviceProperties)),
        0x4E to Message(listOf(negotiatedLlcSapi, negotiatedQos, priorityAndSpare), smDown + mapOf(0x34 to packetFlowIdentifier, 0xC to wlanOffload)),
        0x4F to Message(listOf(smCause), smDown + backOff),
        0x55 to Message(listOf(smCause)),
        0x5B to Message(listOf(Element("requiredQos", Form.LV, show = ::qos), linkedTransaction), smDown + mapOf(0x36 to trafficFlowTemplate, 0xC to wlanOffload)),
        0x5C to Message(listOf(smCause), smUp),
    )

    // ── Mobility management (§9.2) ────────────────────────────────────────

    private val secondClassmark = Element("mobileStationClassmark2", Form.LV, show = NasCapabilities::classmark2)
    private val t3246 = mapOf(0x36 to Element("t3246Value", Form.TLV, show = NasLte::timer))

    private val MM: Map<Int, Message> = mapOf(
        0x01 to Message(listOf(firstClassmark, mobileIdentity)),
        0x02 to Message(
            listOf(locationArea),
            mapOf(
                0x17 to Element("mobileIdentity", Form.TLV, show = ::identity), 0xA1 to Element("followOnProceed", Form.T), 0xA2 to Element("ctsPermission", Form.T),
                0x4A to equivalentPlmns, 0x34 to emergencyNumbers, 0x35 to Element("perMsT3212", Form.TLV, show = NasLte::timer3),
            ),
        ),
        0x04 to Message(listOf(rejectCause), t3246),
        0x08 to Message(
            listOf(
                Halves("locationUpdatingType", flagged(listOf("normal location updating", "periodic updating", "IMSI attach"), "follow-on request pending"), "cipheringKeySequenceNumber", keySequence),
                locationArea, firstClassmark, mobileIdentity,
            ),
            mapOf(0x33 to Element("mobileStationClassmark2", Form.TLV, show = NasCapabilities::classmark2), 0xC to additionalUpdateParameters, 0xD to deviceProperties, 0xE to msNetworkFeatureSupport),
        ),
        0x11 to NOTHING,
        0x12 to Message(listOf(keySequenceAndSpare, Element("authenticationParameterRand", Form.V, 16)), mapOf(0x20 to Element("authenticationParameterAutn", Form.TLV, show = ::autn))),
        0x14 to Message(listOf(Element("authenticationResponseParameter", Form.V, 4)), mapOf(0x21 to Element("authenticationResponseParameterExtension", Form.TLV))),
        0x18 to Message(listOf(Halves("identityType", identityType, null))),
        0x19 to Message(
            listOf(mobileIdentity),
            mapOf(0xE to ptmsiType, 0x1B to Element("routingAreaIdentification", Form.TLV, show = ::rai), 0x19 to Element("ptmsiSignature", Form.TLV)),
        ),
        0x1A to Message(listOf(locationArea, mobileIdentity)),
        0x1B to NOTHING,
        0x1C to Message(listOf(rejectCause), mapOf(0x22 to Element("authenticationFailureParameter", Form.TLV, show = ::auts))),
        0x21 to NOTHING,
        0x22 to Message(listOf(rejectCause), t3246),
        0x23 to NOTHING,
        0x24 to Message(
            listOf(
                Halves(
                    "cmServiceType",
                    half(listOf("", "mobile originating call or packet mode connection", "emergency call", "", "short message service", "", "", "", "supplementary service activation", "voice group call", "voice broadcast call", "location services")),
                    "cipheringKeySequenceNumber", keySequence,
                ),
                secondClassmark, mobileIdentity,
            ),
            mapOf(0x8 to Element("priority", Form.HALF), 0xC to additionalUpdateParameters, 0xD to deviceProperties),
        ),
        0x25 to Message(listOf(Element("pdAndSapi", Form.V, 1))),
        0x28 to Message(
            listOf(keySequenceAndSpare, secondClassmark, mobileIdentity),
            mapOf(0x13 to Element("locationAreaIdentification", Form.TV, 6, NasLte::lai), 0xD to deviceProperties),
        ),
        0x29 to Message(listOf(rejectCause)),
        0x30 to NOTHING,
        0x31 to Message(listOf(rejectCause)),
        0x32 to Message(emptyList(), information),
    )

    // ── Call control (§9.3) ───────────────────────────────────────────────

    private val causeFirst = Element("cause", Form.LV, show = ::callCause)
    private val causeLater = Element("cause", Form.TLV, show = ::callCause)
    private val bearerCapability = Element("bearerCapability", Form.TLV, show = NasCapabilities::bearerCapability)
    private val facility = Element("facility", Form.TLV)
    private val progressIndicator = Element("progressIndicator", Form.TLV, show = ::progress)
    private val userUser = Element("userUser", Form.TLV)
    private val ssVersion = Element("ssVersionIndicator", Form.TLV)
    private val repeatIndicator = Element("repeatIndicator", Form.HALF)
    private val callControlCapabilities = Element("callControlCapabilities", Form.TLV, show = ::callControlCapabilities)
    private val networkCallControlCapabilities = Element("networkCallControlCapabilities", Form.TLV)
    private val streamIdentifier = Element("streamIdentifier", Form.TLV)
    private val supportedCodecs = Element("supportedCodecs", Form.TLV, show = NasCapabilities::supportedCodecs)

    /** DTMF key (§10.5.4.17): one IA5 character. */
    private val keypad = mapOf(0x2C to Element("keypadFacility", Form.TV, 2, { name, b -> leaf(name, (u8(b, 0) and 0x7F).toChar().toString()) }))

    /** Shared by release and release complete: up to two causes and supplementary service IEs. */
    private val release = mapOf(0x08 to causeLater, 0x1C to facility, 0x7E to userUser, 0x7F to ssVersion)

    private val CC: Map<Int, Message> = mapOf(
        0x01 to Message(emptyList(), mapOf(0x1C to facility, 0x1E to progressIndicator, 0x7E to userUser, 0x7F to ssVersion)),
        0x02 to Message(
            emptyList(),
            mapOf(
                0xD to repeatIndicator, 0x04 to bearerCapability, 0x1C to facility, 0x1E to progressIndicator, 0x8 to Element("priorityGranted", Form.HALF),
                0x2F to networkCallControlCapabilities,
            ),
        ),
        0x03 to Message(listOf(Element("progressIndicator", Form.LV, show = ::progress)), mapOf(0x7E to userUser)),
        // Network and phone SETUP share one table: their IEIs don't clash.
        0x05 to Message(
            emptyList(),
            mapOf(
                0xD to repeatIndicator, 0x04 to bearerCapability, 0x1C to facility, 0x1E to progressIndicator, 0x34 to Element("signal", Form.TV, 2, cause(SIGNALS)),
                0x5C to Element("callingPartyBcdNumber", Form.TLV, show = ::bcdNumber), 0x5D to Element("callingPartySubaddress", Form.TLV),
                0x5E to Element("calledPartyBcdNumber", Form.TLV, show = ::bcdNumber), 0x6D to Element("calledPartySubaddress", Form.TLV),
                0x74 to Element("redirectingPartyBcdNumber", Form.TLV, show = ::bcdNumber), 0x75 to Element("redirectingPartySubaddress", Form.TLV),
                0x7C to Element("lowLayerCompatibility", Form.TLV), 0x7D to Element("highLayerCompatibility", Form.TLV), 0x7E to userUser, 0x7F to ssVersion,
                0x8 to Element("priority", Form.HALF), 0x19 to Element("alertingPattern", Form.TLV), 0x2F to networkCallControlCapabilities,
                0x3A to Element("causeOfNoCli", Form.TLV), 0x41 to Element("backupBearerCapability", Form.TLV, show = NasCapabilities::bearerCapability),
                0xA1 to Element("clirSuppression", Form.T), 0xA2 to Element("clirInvocation", Form.T), 0x15 to callControlCapabilities,
                0x1D to Element("facilityAdvancedRecallAlignment", Form.TLV), 0x1B to Element("facilityRecallAlignmentNotEssential", Form.TLV),
                0x2D to streamIdentifier, 0x40 to supportedCodecs, 0xA3 to Element("redial", Form.T),
            ),
        ),
        0x07 to Message(
            emptyList(),
            mapOf(
                0x1C to facility, 0x1E to progressIndicator, 0x4C to Element("connectedNumber", Form.TLV, show = ::bcdNumber),
                0x4D to Element("connectedSubaddress", Form.TLV), 0x7E to userUser, 0x7F to ssVersion, 0x2D to streamIdentifier,
            ),
        ),
        0x08 to Message(
            emptyList(),
            mapOf(0xD to repeatIndicator, 0x04 to bearerCapability, 0x08 to causeLater, 0x15 to callControlCapabilities, 0x2D to streamIdentifier, 0x40 to supportedCodecs),
        ),
        0x0E to Message(emptyList(), mapOf(0x04 to bearerCapability, 0x2D to streamIdentifier, 0x40 to supportedCodecs, 0x2E to Element("emergencyCategory", Form.TLV, show = NasLte::emergencyCategory))),
        0x0F to NOTHING,
        0x18 to NOTHING,
        0x19 to NOTHING,
        0x1A to Message(listOf(causeFirst)),
        0x1C to NOTHING,
        0x1D to NOTHING,
        0x1E to Message(listOf(causeFirst)),
        0x25 to Message(
            listOf(causeFirst),
            mapOf(0x1C to facility, 0x1E to progressIndicator, 0x7E to userUser, 0x7F to ssVersion, 0x7B to Element("allowedActions", Form.TLV)),
        ),
        0x2A to Message(emptyList(), release),
        0x2D to Message(emptyList(), release),
        0x31 to NOTHING,
        0x32 to NOTHING,
        0x34 to NOTHING,
        0x35 to Message(emptyList(), keypad),
        0x36 to Message(emptyList(), keypad),
        0x37 to Message(listOf(causeFirst)),
        0x3A to Message(listOf(Element("facility", Form.LV)), mapOf(0x7F to ssVersion)),
        0x3D to Message(
            listOf(causeFirst, Element("callState", Form.V, 1, { name, b -> leaf(name, named(CALL_STATES, u8(b, 0) and 0x3F)) })),
            mapOf(0x24 to Element("auxiliaryStates", Form.TLV)),
        ),
        0x3E to Message(listOf(Element("notificationIndicator", Form.V, 1, { name, b -> leaf(name, half(listOf("user suspended", "user resumed", "bearer change"))(u8(b, 0) and 0x7F)) }))),
    )

    // ── SMS (TS 24.011) ───────────────────────────────────────────────────

    /** CP layer (§7.2): CP-DATA carries an RP message, CP-ERROR a cause, CP-ACK only the header. */
    private val SMS: Map<Int, Message> = mapOf(
        0x01 to Message(listOf(Element("cpUserData", Form.LV, show = ::relayMessage))),
        0x04 to NOTHING,
        0x10 to Message(listOf(Element("cpCause", Form.V, 1, cause(CP_CAUSES)))),
    )


    /**
     * An SMS carried by LTE or 5G NAS (TS 24.301 §9.9.3.22, TS 24.501 §9.11.3.39: CP-DATA, CP-ACK or CP-ERROR), decoded
     * in place under [name]; null if the bytes are not an SMS message.
     */
    internal fun sms(name: String, b: ByteArray): AsnNode? =
        if (b.size >= 2 && u8(b, 0) and 0x0F == 9) decode(b, null)?.let { AsnNode(name, null, it.children) } else null

    /**
     * RP layer by type without the direction bit (§7.3): RP-DATA, RP-ACK, RP-ERROR, RP-SMMA. The TPDU's type bits
     * depend on the direction, and a report carries a failure cause only in RP-ERROR (TS 23.040 §9.2.2.1a, §9.2.2.2a).
     */
    private fun relayLayouts(fromPhone: Boolean): List<Message> {
        fun unit(form: Form, error: Boolean) = Element("tpdu", form, show = { name, b -> SmsTpdu.decode(name, b, fromPhone, error) })
        return listOf(
            Message(listOf(Element("rpOriginatorAddress", Form.LV, show = ::bcdNumber), Element("rpDestinationAddress", Form.LV, show = ::bcdNumber), unit(Form.LV, error = false))),
            Message(emptyList(), mapOf(0x41 to unit(Form.TLV, error = false))),
            Message(listOf(Element("rpCause", Form.LV, show = { name, b -> leaf(name, named(RP_CAUSES, u8(b, 0) and 0x7F)) })), mapOf(0x41 to unit(Form.TLV, error = true))),
            NOTHING,
        )
    }

    private val RELAY_FROM_PHONE = relayLayouts(fromPhone = true)
    private val RELAY_TO_PHONE = relayLayouts(fromPhone = false)

    // ── Message ───────────────────────────────────────────────────────────

    /**
     * A protocol by discriminator (TS 24.007 §11.2.3.1.1): whether the first octet's other nibble is a TI (else a skip
     * indicator), whether the TI may extend into a second octet, whether the message type octet holds the send sequence
     * number, and the messages.
     */
    private class Protocol(val name: String, val discriminator: String, val transaction: Boolean, val extendedTi: Boolean, val sequenced: Boolean, val names: Map<Int, String>, val messages: Map<Int, Message>)

    private val PROTOCOLS = mapOf(
        8 to Protocol("GMM", "GPRS mobility management", transaction = false, extendedTi = false, sequenced = false, L3.GMM, GMM),
        10 to Protocol("SM", "GPRS session management", transaction = true, extendedTi = true, sequenced = false, L3.GSM_SM_TYPES, SM),
        5 to Protocol("MM", "mobility management", transaction = false, extendedTi = false, sequenced = true, L3.GSM_MM_TYPES, MM),
        3 to Protocol("CC", "call control", transaction = true, extendedTi = false, sequenced = true, L3.GSM_CC_TYPES, CC),
        9 to Protocol("SMS", "short message service", transaction = true, extendedTi = false, sequenced = false, L3.SMS_TYPES, SMS),
        // Supplementary services: header only; components (TS 24.080) stay bytes.
        11 to Protocol("SS", "supplementary services", transaction = true, extendedTi = false, sequenced = true, L3.SS_TYPES, emptyMap()),
    )

    /**
     * [message] is the L3 message from its protocol discriminator on. [uplink] distinguishes phone and network GPRS
     * detach; null if unknown. Returns null if the bytes are not a message of these protocols.
     */
    fun decode(message: ByteArray, uplink: Boolean?, trace: NasTrace? = null): AsnNode? {
        if (message.size < 2) return null
        val first = u8(message, 0)
        val protocol = PROTOCOLS[first and 0x0F] ?: return null
        val parts = ArrayList<AsnNode>()
        parts += leaf("protocolDiscriminator", protocol.discriminator)
        var at = 1
        if (protocol.transaction) {
            // The flag gives the originating side; the value pairs the two sides' messages.
            parts += leaf("tiFlag", if (first and 0x80 != 0) "1 (to the originator)" else "0 (from the originator)")
            var value = (first shr 4) and 0x07
            // TS 24.007 §11.2.3.1.3: 7 moves the value to the next octet, after an extension bit.
            if (value == 7 && protocol.extendedTi) {
                if (message.size < 3) return null
                value = u8(message, 1) and 0x7F
                at = 2
            }
            parts += leaf("tiValue", value.toString())
        } else if (first shr 4 != 0) {
            // TS 24.007 §11.2.3.1.2: 0 on every valid message; shown only when non-zero.
            parts += leaf("skipIndicator", (first shr 4).toString())
        }
        val octet = u8(message, at)
        val type = if (protocol.sequenced) octet and 0x3F else octet
        parts += leaf("messageType", "0x%02x".format(type) + (protocol.names[type]?.let { " ($it)" } ?: ""))
        // TS 24.007 §11.2.3.2.1: the phone numbers its MM, CC and SS messages in the top two bits; the network sends 0.
        if (protocol.sequenced && (uplink != false || octet shr 6 != 0)) parts += leaf("sendSequenceNumber", (octet shr 6).toString())
        val layout = if (protocol.messages === GMM && type == 0x05) (if (uplink == false) DETACH_FROM_NETWORK else DETACH_FROM_MS) else protocol.messages[type]
        body(parts, message, at + 1, layout, trace)
        return AsnNode(protocol.name, null, parts)
    }
}
