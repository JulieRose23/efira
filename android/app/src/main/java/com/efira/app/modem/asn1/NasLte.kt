package com.efira.app.modem.asn1

/**
 * LTE NAS (TS 24.301) decoder: each EMM and ESM message's mandatory IEs in spec order, then optional IEs by IEI, with
 * common values decoded (identities, TAIs, timers, network name and time, APN, address, bit rates). Unknown messages
 * or IEs are shown as bytes and never stop the rest, since every IE carries its own length.
 */
internal object NasLte {
    /**
     * IE format: value only, length + value, IEI + length + value; T is an IEI with no value (used in 2G/3G NAS). The
     * tables and the walker are shared with NasGsm.
     */
    internal enum class Form { V, LV, LVE, T, TV, TLV, TLVE, HALF }

    /** [half] formats the four bits of an optional half-octet IE; defaults to the number. */
    internal class Element(val name: String, val form: Form, val size: Int = 0, val show: (String, ByteArray) -> AsnNode = ::raw, val half: (Int) -> String = Int::toString)

    /** Two half-octet values in one octet: the low nibble first, as the spec orders them. */
    internal class Halves(val low: String, val showLow: (Int) -> String, val high: String?, val showHigh: (Int) -> String = Int::toString)

    internal class Message(val mandatory: List<Any>, val optional: Map<Int, Element> = emptyMap())

    internal fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
    internal fun raw(name: String, bytes: ByteArray) = leaf(name, AsnSchema.hex(bytes))
    internal fun u8(bytes: ByteArray, at: Int) = bytes.getOrNull(at)?.toInt()?.and(0xFF) ?: 0

    // ── Values ────────────────────────────────────────────────────────────

    internal fun plmn(b: ByteArray, at: Int): String {
        fun digit(v: Int) = if (v in 0..9) ('0' + v).toString() else ""
        val mcc = digit(u8(b, at) and 0xF) + digit(u8(b, at) shr 4) + digit(u8(b, at + 1) and 0xF)
        val mnc = digit(u8(b, at + 2) and 0xF) + digit(u8(b, at + 2) shr 4) + digit(u8(b, at + 1) shr 4)
        return "$mcc-$mnc"
    }

    /** IMSI or IMEI digits: the first in the high nibble of the first octet, then low, high, and so on. */
    private fun digits(b: ByteArray): String = buildString {
        if (b.isEmpty()) return@buildString
        append((u8(b, 0) shr 4).toString(16))
        for (index in 1 until b.size) {
            append((u8(b, index) and 0xF).toString(16))
            val upper = u8(b, index) shr 4
            if (upper != 0xF) append(upper.toString(16))
        }
    }

    private fun epsIdentity(name: String, b: ByteArray): AsnNode = when (u8(b, 0) and 0x07) {
        6 -> if (b.size < 11) raw(name, b) else AsnNode(
            name, null,
            listOf(
                leaf("type", "GUTI"), leaf("plmn", plmn(b, 1)), leaf("mmeGroupId", ((u8(b, 4) shl 8) or u8(b, 5)).toString()),
                leaf("mmeCode", u8(b, 6).toString()), leaf("m-TMSI", AsnSchema.hex(b.copyOfRange(7, 11))),
            ),
        )
        1 -> AsnNode(name, null, listOf(leaf("type", "IMSI"), leaf("digits", digits(b))))
        3 -> AsnNode(name, null, listOf(leaf("type", "IMEI"), leaf("digits", digits(b))))
        else -> raw(name, b)
    }

    internal fun mobileIdentity(name: String, b: ByteArray): AsnNode = when (u8(b, 0) and 0x07) {
        1 -> AsnNode(name, null, listOf(leaf("type", "IMSI"), leaf("digits", digits(b))))
        2 -> AsnNode(name, null, listOf(leaf("type", "IMEI"), leaf("digits", digits(b))))
        3 -> AsnNode(name, null, listOf(leaf("type", "IMEISV"), leaf("digits", digits(b))))
        4 -> AsnNode(name, null, listOf(leaf("type", "TMSI"), leaf("tmsi", AsnSchema.hex(b.copyOfRange(1, b.size)))))
        else -> raw(name, b)
    }

    private fun tai(name: String, b: ByteArray): AsnNode =
        if (b.size < 5) raw(name, b) else leaf(name, "${plmn(b, 0)} TAC ${(u8(b, 3) shl 8) or u8(b, 4)}")

    internal fun lai(name: String, b: ByteArray): AsnNode =
        if (b.size < 5) raw(name, b) else leaf(name, "${plmn(b, 0)} LAC ${(u8(b, 3) shl 8) or u8(b, 4)}")

    /**
     * TAI partial lists: one PLMN with several TACs, one PLMN with consecutive TACs from the first, or PLMN/TAC pairs.
     * [tac] is the TAC size in octets: two in LTE, three in 5G (24.501 §9.11.3.9).
     */
    internal fun taiList(name: String, b: ByteArray, tac: Int = 2): AsnNode {
        fun code(at: Int) = (0 until tac).fold(0) { value, it -> (value shl 8) or u8(b, at + it) }
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val head = u8(b, at)
            val count = (head and 0x1F) + 1
            at++
            when ((head shr 5) and 0x03) {
                0 -> {
                    if (at + 3 + count * tac > b.size) break
                    val network = plmn(b, at)
                    repeat(count) { out += leaf("[${out.size}]", "$network TAC ${code(at + 3 + it * tac)}") }
                    at += 3 + count * tac
                }
                1 -> {
                    if (at + 3 + tac > b.size) break
                    val first = code(at + 3)
                    out += leaf("[${out.size}]", "${plmn(b, at)} TAC $first…${first + count - 1}")
                    at += 3 + tac
                }
                else -> {
                    if (at + count * (3 + tac) > b.size) break
                    repeat(count) { out += leaf("[${out.size}]", "${plmn(b, at + it * (3 + tac))} TAC ${code(at + 3 + it * (3 + tac))}") }
                    at += count * (3 + tac)
                }
            }
        }
        return if (out.isEmpty()) raw(name, b) else AsnNode(name, null, out)
    }

    internal fun plmnList(name: String, b: ByteArray) = AsnNode(name, null, List(b.size / 3) { leaf("[$it]", plmn(b, it * 3)) })

    /**
     * Emergency number list (24.008 §10.5.3.13), also used by 5G: each number with its services ("112 (police,
     * ambulance)"), or just the number if none are given.
     */
    internal fun emergencyNumbers(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val length = u8(b, at)
            if (length < 1 || at + 1 + length > b.size) return raw(name, b)
            val number = (at + 2 until at + 1 + length).flatMap { listOf(u8(b, it) and 0x0F, u8(b, it) shr 4) }.filter { it <= 9 }.joinToString("")
            val services = emergencyServices(u8(b, at + 1))
            out += leaf("[${out.size}]", if (services.isEmpty()) number else "$number (${services.joinToString(", ")})")
            at += 1 + length
        }
        return AsnNode(name, null, out)
    }

    /**
     * Emergency service category (24.008 §10.5.4.33, Table 10.5.135d; also EF.ECC's last byte): bits 1–5 the services,
     * bit 6 an eCall started by hand, bit 7 one the vehicle started; bit 8 spare.
     */
    internal fun emergencyServices(category: Int): List<String> {
        val named = EMERGENCY_SERVICES.filterIndexed { bit, _ -> category and (1 shl bit) != 0 }
        // All five services read as one.
        return if (category and 0x1F == 0x1F) listOf("all services") + named.drop(5) else named
    }

    /** The Emergency category IE of CC Emergency Setup: "0x02 (ambulance)". */
    internal fun emergencyCategory(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return raw(name, b)
        val services = emergencyServices(u8(b, 0))
        return leaf(name, "0x%02x (%s)".format(u8(b, 0), if (services.isEmpty()) "no category" else services.joinToString(", ")))
    }

    private val EMERGENCY_SERVICES = listOf("police", "ambulance", "fire brigade", "marine guard", "mountain rescue", "manually initiated eCall", "automatically initiated eCall")

    private fun span(seconds: Long): String = when {
        seconds % 3600 == 0L -> "${seconds / 3600} h"
        seconds % 60 == 0L -> "${seconds / 60} min"
        else -> "$seconds s"
    }

    /** GPRS timer: 3 bits of unit (2 s, 1 min, 6 min; 7 = deactivated), 5 bits of value. */
    internal fun timer(name: String, b: ByteArray): AsnNode {
        val value = (u8(b, 0) and 0x1F).toLong()
        return leaf(name, when (u8(b, 0) shr 5) {
            0 -> span(value * 2)
            1 -> span(value * 60)
            2 -> span(value * 360)
            7 -> "deactivated"
            else -> span(value * 60)
        })
    }

    /** GPRS timer 3 (extended periodic timer): other units, up to 320 hours per step. */
    internal fun timer3(name: String, b: ByteArray): AsnNode {
        val value = (u8(b, 0) and 0x1F).toLong()
        return leaf(name, when (u8(b, 0) shr 5) {
            0 -> span(value * 600)
            1 -> span(value * 3600)
            2 -> span(value * 36_000)
            3 -> span(value * 2)
            4 -> span(value * 30)
            5 -> span(value * 60)
            6 -> span(value * 320 * 3600)
            else -> "deactivated"
        })
    }

    internal fun cause(names: Map<Int, String>): (String, ByteArray) -> AsnNode = { name, b -> leaf(name, names[u8(b, 0)]?.let { "${u8(b, 0)} ($it)" } ?: u8(b, 0).toString()) }


    internal fun ueNetworkCapability(name: String, b: ByteArray) = NasCapabilities.ueNetworkCapability(name, b)

    private fun algorithms(name: String, b: ByteArray) = AsnNode(name, null, listOf(leaf("ciphering", "EEA${(u8(b, 0) shr 4) and 7}"), leaf("integrity", "EIA${u8(b, 0) and 7}")))

    internal fun apn(name: String, b: ByteArray): AsnNode {
        val labels = ArrayList<String>()
        var at = 0
        while (at < b.size) {
            val length = u8(b, at)
            if (length == 0 || at + 1 + length > b.size) return raw(name, b)
            labels += String(b, at + 1, length, Charsets.US_ASCII)
            at += 1 + length
        }
        return leaf(name, labels.joinToString("."))
    }

    internal fun ipv4(b: ByteArray, at: Int) = (0..3).joinToString(".") { u8(b, at + it).toString() }

    private fun pdnAddress(name: String, b: ByteArray): AsnNode {
        val parts = ArrayList<AsnNode>()
        when (u8(b, 0) and 0x07) {
            1 -> if (b.size >= 5) { parts += leaf("type", "IPv4"); parts += leaf("ipv4", ipv4(b, 1)) }
            2 -> if (b.size >= 9) { parts += leaf("type", "IPv6"); parts += leaf("ipv6InterfaceIdentifier", AsnSchema.hex(b.copyOfRange(1, 9))) }
            3 -> if (b.size >= 13) {
                parts += leaf("type", "IPv4v6")
                parts += leaf("ipv6InterfaceIdentifier", AsnSchema.hex(b.copyOfRange(1, 9)))
                parts += leaf("ipv4", ipv4(b, 9))
            }
        }
        return if (parts.isEmpty()) raw(name, b) else AsnNode(name, null, parts)
    }

    /**
     * EPS QoS (§9.9.4.3): the QCI and, for a GBR bearer, maximum and guaranteed rates per direction: one octet each,
     * then one octet each extending the range (as in APN-AMBR), then one more each up to 10 Gbit/s (as 24.008 QoS).
     */
    internal fun qos(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return raw(name, b)
        val parts = arrayListOf(leaf("qci", u8(b, 0).toString()))
        if (b.size >= 5) {
            fun octet(at: Int) = if (at < b.size) u8(b, at) else 0
            listOf("mbrUplink", "mbrDownlink", "gbrUplink", "gbrDownlink").forEachIndexed { index, label ->
                val extended2 = octet(9 + index)
                parts += leaf(label, rate(if (extended2 != 0) bitRateExtended2(extended2) else ambrKbps(u8(b, 1 + index), octet(5 + index), 0)))
            }
        } else if (b.size > 1) {
            parts += leaf("bitRates", AsnSchema.hex(b.copyOfRange(1, b.size)))
        }
        return AsnNode(name, null, parts)
    }

    /** Second bit rate extension (§9.9.4.3, as 24.008 §10.5.6.5): 260 Mbit/s to 10 Gbit/s. */
    private fun bitRateExtended2(value: Int): Long = when (value) {
        in 1..61 -> 256_000L + value * 4_000L
        in 62..161 -> 500_000L + (value - 61) * 10_000L
        in 162..246 -> 1_500_000L + (value - 161) * 100_000L
        else -> 10_000_000L
    }

    /**
     * Extended EPS QoS (§9.9.4.30): maximum and guaranteed rates beyond EPS QoS's range, each pair with its unit
     * (200 kbit/s, 1 Mbit/s, then 4 Mbit/s and up by factors of four).
     */
    internal fun extendedQos(name: String, b: ByteArray): AsnNode {
        if (b.size < 10) return raw(name, b)
        fun value(at: Int) = (u8(b, at) shl 8) or u8(b, at + 1)
        return AsnNode(
            name, null,
            listOf(
                leaf("mbrUplink", unitRate(u8(b, 0), value(1), qos = true)), leaf("mbrDownlink", unitRate(u8(b, 0), value(3), qos = true)),
                leaf("gbrUplink", unitRate(u8(b, 5), value(6), qos = true)), leaf("gbrDownlink", unitRate(u8(b, 5), value(8), qos = true)),
            ),
        )
    }

    /**
     * Extended APN-AMBR (§9.9.4.29): per-direction rate in its unit (4 Mbit/s up by factors of 4), beyond 65280 Mbit/s.
     */
    internal fun extendedApnAmbr(name: String, b: ByteArray): AsnNode {
        if (b.size < 6) return raw(name, b)
        return AsnNode(
            name, null,
            listOf(
                leaf("downlink", unitRate(u8(b, 0), (u8(b, 1) shl 8) or u8(b, 2), qos = false)),
                leaf("uplink", unitRate(u8(b, 3), (u8(b, 4) shl 8) or u8(b, 5), qos = false)),
            ),
        )
    }

    /**
     * [value] in extended-IE units: 4ⁿ Mbit/s from unit 2; QoS unit 1 is 200 kbit/s; APN-AMBR units 1 and 2 are unused.
     */
    private fun unitRate(unit: Int, value: Int, qos: Boolean): String {
        val kbps = when {
            qos && unit == 1 -> 200.0
            unit >= (if (qos) 2 else 3) -> 1000.0 * Math.pow(4.0, (minOf(unit, 0x15) - 2).toDouble())
            else -> return "$value (unit not used)"
        } * value
        return rate(kbps)
    }

    /** One direction of the AMBR in kbit/s, from its three octets of increasing range. */
    private fun ambrKbps(base: Int, extended: Int, extended2: Int): Long {
        val low = when {
            extended in 1..74 -> 8_600L + extended * 100L
            extended in 75..186 -> 16_000L + (extended - 74) * 1_000L
            extended in 187..250 -> 128_000L + (extended - 186) * 2_000L
            base in 1..63 -> base.toLong()
            base in 64..127 -> 64L + (base - 64) * 8L
            base in 128..254 -> 576L + (base - 128) * 64L
            else -> 0L
        }
        return low + extended2 * 256_000L
    }

    /** kbit/s per unit of [rate]. */
    private val RATE_UNITS = mapOf("Kbps" to 1.0, "Mbps" to 1e3, "Tbps" to 1e9)

    /**
     * Formats a rate, also for 5G sessions, to three decimals at most: Kbps below 1 Mbit/s, Tbps from 1 Tbit/s, Mbps
     * between ("384 Kbps", "1.024 Mbps", "4000 Mbps", "4.295 Tbps").
     */
    internal fun rate(kbps: Long): String = rate(kbps.toDouble())

    internal fun rate(kbps: Double): String {
        val unit = when {
            Math.round(kbps * 1000) < 1_000_000 -> "Kbps"
            Math.round(kbps) < 1_000_000_000 -> "Mbps"
            else -> "Tbps"
        }
        return String.format(java.util.Locale.US, "%.3f", kbps / RATE_UNITS.getValue(unit)).trimEnd('0').trimEnd('.') + " " + unit
    }

    /** The kbit/s of a [rate] text; null for any other text. */
    private fun kbpsOf(text: String): Double? {
        val scale = RATE_UNITS[text.substringAfter(' ', "")] ?: return null
        return text.substringBefore(' ').toDoubleOrNull()?.let { it * scale }
    }

    /**
     * The APN-AMBR of an ESM message, down and up: the Extended APN-AMBR where it is above 65280 Mbit/s (§9.9.4.29:
     * lower values in it are ignored), else the APN-AMBR. The network may send only the extended IE; null without
     * either.
     */
    internal fun apnAmbr(message: AsnNode): Pair<String?, String?>? {
        val plain = message.children.firstOrNull { it.name == "apnAmbr" }
        val extended = message.children.firstOrNull { it.name == "extendedApnAmbr" }
        if (plain == null && extended == null) return null
        fun way(name: String): String? {
            val given = plain?.children?.firstOrNull { it.name == name }?.value
            val wide = extended?.children?.firstOrNull { it.name == name }?.value
            return wide?.takeIf { (kbpsOf(it) ?: 0.0) > 65_280_000.0 } ?: given
        }
        return way("downlink") to way("uplink")
    }

    internal fun ambr(name: String, b: ByteArray) = AsnNode(
        name, null,
        listOf(
            leaf("downlink", rate(ambrKbps(u8(b, 0), if (b.size > 2) u8(b, 2) else 0, if (b.size > 4) u8(b, 4) else 0))),
            leaf("uplink", rate(ambrKbps(u8(b, 1), if (b.size > 3) u8(b, 3) else 0, if (b.size > 5) u8(b, 5) else 0))),
        ),
    )

    private const val GSM = "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ\u001bÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"

    /** Network name: packed GSM 7-bit characters, or UCS-2. */
    internal fun networkName(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return raw(name, b)
        val head = u8(b, 0)
        val text = b.copyOfRange(1, b.size)
        return leaf(name, when ((head shr 4) and 0x07) {
            0 -> buildString {
                val septets = (text.size * 8 - (head and 0x07)) / 7
                for (index in 0 until septets) {
                    val bit = index * 7
                    val value = ((u8(text, bit / 8) or (u8(text, bit / 8 + 1) shl 8)) shr (bit % 8)) and 0x7F
                    append(GSM.getOrElse(value) { '?' })
                }
            }
            1 -> String(text, Charsets.UTF_16BE)
            else -> AsnSchema.hex(text)
        })
    }

    private fun swapped(octet: Int) = (octet and 0x0F) * 10 + (octet shr 4)

    private fun zone(octet: Int): String {
        val quarters = (octet and 0x07) * 10 + (octet shr 4)
        val sign = if (octet and 0x08 != 0) "−" else "+"
        return "UTC$sign${quarters / 4}" + if (quarters % 4 != 0) ":%02d".format(quarters % 4 * 15) else ""
    }

    internal fun timeZone(name: String, b: ByteArray) = leaf(name, zone(u8(b, 0)))

    internal fun timeAndZone(name: String, b: ByteArray): AsnNode =
        if (b.size < 7) raw(name, b) else leaf(name, "20%02d-%02d-%02d %02d:%02d:%02d ".format(swapped(u8(b, 0)), swapped(u8(b, 1)), swapped(u8(b, 2)), swapped(u8(b, 3)), swapped(u8(b, 4)), swapped(u8(b, 5))) + zone(u8(b, 6)))

    internal fun daylightSaving(name: String, b: ByteArray) = leaf(name, listOf("no adjustment", "+1 h", "+2 h").getOrElse(u8(b, 0) and 3) { u8(b, 0).toString() })

    internal fun bearers(name: String, b: ByteArray): AsnNode {
        val active = (0..15).filter { u8(b, it / 8) and (1 shl (it % 8)) != 0 }
        return leaf(name, if (active.isEmpty()) "none" else active.joinToString(", ") { "EBI $it" })
    }

    internal fun voiceDomain(name: String, b: ByteArray) = AsnNode(
        name, null,
        listOf(
            leaf("ueUsageSetting", if (u8(b, 0) and 0x04 != 0) "data centric" else "voice centric"),
            leaf("voiceDomainPreference", listOf("CS voice only", "IMS PS voice only", "CS voice preferred", "IMS PS voice preferred")[u8(b, 0) and 0x03]),
        ),
    )

    internal fun half(names: List<String>): (Int) -> String = { value -> names.getOrNull(value)?.takeIf { it.isNotEmpty() }?.let { "$value ($it)" } ?: value.toString() }

    private val keySet: (Int) -> String = { value -> (if (value and 0x07 == 7) "no key" else (value and 0x07).toString()) + if (value and 0x08 != 0) " (mapped)" else "" }
    private val spare: (Int) -> String = Int::toString

    /** ESM message container (§9.9.3.15): one ESM message; anything else stays bytes. */
    private fun esmContainer(name: String, b: ByteArray): AsnNode = (if (isEsm(b)) decode(b, null) else null)?.let { AsnNode(name, null, it.children) } ?: raw(name, b)

    internal fun isEsm(b: ByteArray): Boolean = b.isNotEmpty() && u8(b, 0) and 0x0F == 0x02

    /**
     * Serving PLMN rate control (§9.9.4.28, also 24.501 §9.11.4.20): uplink NAS data PDUs allowed per 6 minutes;
     * 0xFFFF = not restricted.
     */
    internal fun servingPlmnRateControl(name: String, b: ByteArray): AsnNode {
        if (b.size < 2) return raw(name, b)
        val v = (u8(b, 0) shl 8) or u8(b, 1)
        return leaf(name, if (v == 0xFFFF) "unrestricted" else "$v PDUs / 6 min")
    }

    /** Causes 95–111, the same for every protocol of TS 24.008, 24.301 and 24.501. */
    internal val PROTOCOL_ERRORS = mapOf(
        95 to "semantically incorrect message", 96 to "invalid mandatory information", 97 to "message type non-existent or not implemented",
        98 to "message type not compatible with the protocol state", 99 to "information element non-existent or not implemented",
        100 to "conditional IE error", 101 to "message not compatible with the protocol state", 111 to "protocol error, unspecified",
    )

    /** Table 9.9.3.9.1. */
    private val EMM_CAUSES = mapOf(
        2 to "IMSI unknown in HSS", 3 to "illegal UE", 5 to "IMEI not accepted", 6 to "illegal ME", 7 to "EPS services not allowed",
        8 to "EPS and non-EPS services not allowed", 9 to "UE identity cannot be derived by the network", 10 to "implicitly detached",
        11 to "PLMN not allowed", 12 to "tracking area not allowed", 13 to "roaming not allowed in this tracking area",
        14 to "EPS services not allowed in this PLMN", 15 to "no suitable cells in tracking area", 16 to "MSC temporarily not reachable",
        17 to "network failure", 18 to "CS domain not available", 19 to "ESM failure", 20 to "MAC failure", 21 to "synch failure",
        22 to "congestion", 23 to "UE security capabilities mismatch", 24 to "security mode rejected, unspecified",
        25 to "not authorized for this CSG", 26 to "non-EPS authentication unacceptable", 31 to "redirection to 5GCN required",
        35 to "requested service option not authorized in this PLMN", 36 to "IAB-node operation not authorized",
        39 to "CS service temporarily not available", 40 to "no EPS bearer context activated", 42 to "severe network failure",
        78 to "PLMN not allowed to operate at the present UE location", 80 to "disaster roaming for the determined PLMN not allowed",
    ) + PROTOCOL_ERRORS

    /** Table 9.9.4.4.1. */
    private val ESM_CAUSES = mapOf(
        8 to "operator determined barring", 26 to "insufficient resources", 27 to "missing or unknown APN", 28 to "unknown PDN type",
        29 to "user authentication failed", 30 to "request rejected by serving or PDN gateway", 31 to "request rejected, unspecified",
        32 to "service option not supported", 33 to "requested service option not subscribed", 34 to "service option temporarily out of order",
        35 to "PTI already in use", 36 to "regular deactivation", 37 to "EPS QoS not accepted", 38 to "network failure", 39 to "reactivation requested",
        41 to "semantic error in the TFT operation", 42 to "syntactical error in the TFT operation", 43 to "invalid EPS bearer identity",
        44 to "semantic errors in packet filters", 45 to "syntactical errors in packet filters", 47 to "PTI mismatch",
        49 to "last PDN disconnection not allowed", 50 to "PDN type IPv4 only allowed", 51 to "PDN type IPv6 only allowed",
        52 to "single address bearers only allowed", 53 to "ESM information not received", 54 to "PDN connection does not exist",
        55 to "multiple PDN connections for a given APN not allowed", 56 to "collision with network initiated request",
        57 to "PDN type IPv4v6 only allowed", 58 to "PDN type non IP only allowed", 59 to "unsupported QCI value", 60 to "bearer handling not supported",
        61 to "PDN type Ethernet only allowed", 65 to "maximum number of EPS bearers reached",
        66 to "requested APN not supported in current RAT and PLMN combination", 81 to "invalid PTI value",
        112 to "APN restriction value incompatible with active EPS bearer context", 113 to "multiple accesses to a PDN connection not allowed",
    ) + PROTOCOL_ERRORS

    // ── Shared IEs ────────────────────────────────────────────────────────

    private val emmCause = Element("emmCause", Form.V, 1, cause(EMM_CAUSES))
    private val esmCause = Element("esmCause", Form.V, 1, cause(ESM_CAUSES))
    /** PCOs from the phone ([pco], [epco]) and network ([pcoDown], [epcoDown]); some containers differ by direction. */
    private val pco = Element("protocolConfigurationOptions", Form.TLV, show = { name, b -> ConfigurationOptions.decode(name, b, uplink = true) })
    private val epco = Element("extendedProtocolConfigurationOptions", Form.TLVE, show = { name, b -> ConfigurationOptions.decode(name, b, uplink = true) })
    private val pcoDown = Element("protocolConfigurationOptions", Form.TLV, show = { name, b -> ConfigurationOptions.decode(name, b, uplink = false) })
    private val epcoDown = Element("extendedProtocolConfigurationOptions", Form.TLVE, show = { name, b -> ConfigurationOptions.decode(name, b, uplink = false) })
    private val t3412Extended = Element("t3412ExtendedValue", Form.TLV, show = ::timer3)
    private val t3324 = Element("t3324Value", Form.TLV, show = ::timer)
    private val edrx = Element("extendedDrxParameters", Form.TLV)
    private val keySetAndSpare = Halves("nasKeySetIdentifier", keySet, null)

    /** UE self-description IEs, shared by attach and tracking area update. */
    private val ueOptions = mapOf(
        0x19 to Element("oldPtmsiSignature", Form.TV, 4), 0x50 to Element("additionalGuti", Form.TLV, show = ::epsIdentity),
        0x52 to Element("lastVisitedRegisteredTai", Form.TV, 6, ::tai), 0x5C to Element("drxParameter", Form.TV, 3, NasGsm::drx),
        0x31 to Element("msNetworkCapability", Form.TLV, show = NasCapabilities::msNetworkCapability), 0x13 to Element("oldLocationAreaIdentification", Form.TV, 6, ::lai),
        0x9 to Element("tmsiStatus", Form.HALF), 0x11 to Element("mobileStationClassmark2", Form.TLV, show = NasCapabilities::classmark2), 0x20 to Element("mobileStationClassmark3", Form.TLV, show = NasCapabilities::classmark3),
        0x40 to Element("supportedCodecs", Form.TLV, show = NasCapabilities::supportedCodecs), 0xF to Element("additionalUpdateType", Form.HALF), 0x5D to Element("voiceDomainPreference", Form.TLV, show = ::voiceDomain),
        0xD to Element("deviceProperties", Form.HALF), 0xE to Element("oldGutiType", Form.HALF), 0xC to Element("msNetworkFeatureSupport", Form.HALF),
        0x10 to Element("tmsiBasedNriContainer", Form.TLV, show = NasCapabilities::nriContainer), 0x6A to t3324, 0x5E to t3412Extended, 0x6E to edrx,
        0x6F to Element("ueAdditionalSecurityCapability", Form.TLV, show = NasCapabilities::additionalSecurityCapability), 0x6D to Element("ueStatus", Form.TLV, show = NasCapabilities::ueStatus), 0x17 to Element("additionalInformationRequested", Form.TV, 2),
        0x32 to Element("n1UeNetworkCapability", Form.TLV), 0x34 to Element("ueRadioCapabilityIdAvailability", Form.TLV),
    )

    /** Network IEs in attach and TAU accepts. */
    private val networkOptions = mapOf(
        0x50 to Element("guti", Form.TLV, show = ::epsIdentity), 0x13 to Element("locationAreaIdentification", Form.TV, 6, ::lai),
        0x23 to Element("msIdentity", Form.TLV, show = ::mobileIdentity), 0x53 to Element("emmCause", Form.TV, 2, cause(EMM_CAUSES)),
        0x17 to Element("t3402Value", Form.TV, 2, ::timer), 0x59 to Element("t3423Value", Form.TV, 2, ::timer),
        0x4A to Element("equivalentPlmns", Form.TLV, show = ::plmnList), 0x34 to Element("emergencyNumberList", Form.TLV, show = ::emergencyNumbers),
        0x64 to Element("epsNetworkFeatureSupport", Form.TLV, show = NasCapabilities::epsNetworkFeatureSupport), 0xF to Element("additionalUpdateResult", Form.HALF),
        0x5E to t3412Extended, 0x6A to t3324, 0x6E to edrx, 0x65 to Element("dcnId", Form.TLV), 0xE to Element("smsServicesStatus", Form.HALF),
        0x6B to Element("t3448Value", Form.TLV, show = ::timer), 0xC to Element("networkPolicy", Form.HALF), 0x6C to Element("t3447Value", Form.TLV, show = ::timer3),
        0x7A to Element("extendedEmergencyNumberList", Form.TLVE), 0x7C to Element("cipheringKeyData", Form.TLVE), 0x66 to Element("ueRadioCapabilityId", Form.TLV),
    )

    private val smsContainer = Element("nasMessageContainer", Form.LV, show = { name, b -> NasGsm.sms(name, b) ?: raw(name, b) })

    private val EMM: Map<Int, Message> = mapOf(
        0x41 to Message(
            listOf(
                Halves("epsAttachType", half(listOf("", "EPS attach", "combined EPS/IMSI attach", "", "", "", "EPS emergency attach")), "nasKeySetIdentifier", keySet),
                Element("epsMobileIdentity", Form.LV, show = ::epsIdentity), Element("ueNetworkCapability", Form.LV, show = ::ueNetworkCapability),
                Element("esmMessageContainer", Form.LVE, show = ::esmContainer),
            ),
            ueOptions,
        ),
        0x42 to Message(
            listOf(
                Halves("epsAttachResult", half(listOf("", "EPS only", "combined EPS/IMSI attach")), null),
                Element("t3412Value", Form.V, 1, ::timer), Element("taiList", Form.LV, show = ::taiList), Element("esmMessageContainer", Form.LVE, show = ::esmContainer),
            ),
            networkOptions,
        ),
        0x43 to Message(listOf(Element("esmMessageContainer", Form.LVE, show = ::esmContainer))),
        0x44 to Message(listOf(emmCause), mapOf(0x78 to Element("esmMessageContainer", Form.TLVE, show = ::esmContainer), 0x5F to Element("t3346Value", Form.TLV, show = ::timer), 0x16 to Element("t3402Value", Form.TLV, show = ::timer), 0xA to Element("extendedEmmCause", Form.HALF))),
        0x46 to Message(emptyList()),
        0x48 to Message(
            listOf(
                Halves("epsUpdateType", { value -> listOf("TA updating", "combined TA/LA updating", "combined TA/LA updating with IMSI attach", "periodic updating").getOrElse(value and 7) { (value and 7).toString() } + if (value and 8 != 0) ", bearers requested" else "" }, "nasKeySetIdentifier", keySet),
                Element("oldGuti", Form.LV, show = ::epsIdentity),
            ),
            ueOptions + mapOf(
                0xB to Element("nonCurrentNativeNasKeySetIdentifier", Form.HALF), 0x8 to Element("gprsCipheringKeySequenceNumber", Form.HALF),
                0x55 to Element("nonceUe", Form.TV, 5), 0x58 to Element("ueNetworkCapability", Form.TLV, show = ::ueNetworkCapability),
                0xA to Element("ueRadioCapabilityInformationUpdateNeeded", Form.HALF), 0x57 to Element("epsBearerContextStatus", Form.TLV, show = ::bearers),
            ),
        ),
        0x49 to Message(
            listOf(Halves("epsUpdateResult", half(listOf("TA updated", "combined TA/LA updated", "", "", "TA updated and ISR activated", "combined TA/LA updated and ISR activated")), null)),
            networkOptions + mapOf(0x5A to Element("t3412Value", Form.TV, 2, ::timer), 0x54 to Element("taiList", Form.TLV, show = ::taiList), 0x57 to Element("epsBearerContextStatus", Form.TLV, show = ::bearers)),
        ),
        0x4A to Message(emptyList()),
        0x4B to Message(listOf(emmCause), mapOf(0x5F to Element("t3346Value", Form.TLV, show = ::timer), 0xA to Element("extendedEmmCause", Form.HALF))),
        0x4C to Message(
            listOf(Halves("serviceType", spare, "nasKeySetIdentifier", keySet), Element("m-TMSI", Form.LV, show = ::mobileIdentity)),
            mapOf(0xB to Element("csfbResponse", Form.HALF), 0x57 to Element("epsBearerContextStatus", Form.TLV, show = ::bearers), 0xD to Element("deviceProperties", Form.HALF)),
        ),
        0x4E to Message(listOf(emmCause), mapOf(0x5B to Element("t3442Value", Form.TV, 2, ::timer), 0x5F to Element("t3346Value", Form.TLV, show = ::timer))),
        0x50 to Message(listOf(Element("guti", Form.LV, show = ::epsIdentity)), mapOf(0x54 to Element("taiList", Form.TLV, show = ::taiList))),
        0x51 to Message(emptyList()),
        0x52 to Message(listOf(keySetAndSpare, Element("authenticationParameterRand", Form.V, 16), Element("authenticationParameterAutn", Form.LV, show = NasGsm::autn))),
        0x53 to Message(listOf(Element("authenticationResponseParameter", Form.LV))),
        0x54 to Message(emptyList()),
        0x5C to Message(listOf(emmCause), mapOf(0x30 to Element("authenticationFailureParameter", Form.TLV, show = NasGsm::auts))),
        0x55 to Message(listOf(Halves("identityType", half(listOf("", "IMSI", "IMEI", "IMEISV", "TMSI")), null))),
        0x56 to Message(listOf(Element("mobileIdentity", Form.LV, show = ::mobileIdentity))),
        0x5D to Message(
            listOf(Element("selectedNasSecurityAlgorithms", Form.V, 1, ::algorithms), keySetAndSpare, Element("replayedUeSecurityCapabilities", Form.LV, show = NasCapabilities::securityCapability)),
            mapOf(
                0xC to Element("imeisvRequest", Form.HALF), 0x55 to Element("replayedNonceUe", Form.TV, 5), 0x56 to Element("nonceMme", Form.TV, 5),
                0x4F to Element("hashMme", Form.TLV), 0x6F to Element("replayedUeAdditionalSecurityCapability", Form.TLV, show = NasCapabilities::additionalSecurityCapability), 0x37 to Element("ueRadioCapabilityIdRequest", Form.TLV),
            ),
        ),
        0x5E to Message(emptyList(), mapOf(0x23 to Element("imeisv", Form.TLV, show = ::mobileIdentity), 0x79 to Element("replayedNasMessageContainer", Form.TLVE), 0x66 to Element("ueRadioCapabilityId", Form.TLV))),
        0x5F to Message(listOf(emmCause)),
        0x60 to Message(listOf(emmCause)),
        0x61 to Message(
            emptyList(),
            mapOf(
                0x43 to Element("fullNameForNetwork", Form.TLV, show = ::networkName), 0x45 to Element("shortNameForNetwork", Form.TLV, show = ::networkName),
                0x46 to Element("localTimeZone", Form.TV, 2, ::timeZone), 0x47 to Element("universalTimeAndLocalTimeZone", Form.TV, 8, ::timeAndZone),
                0x49 to Element("networkDaylightSavingTime", Form.TLV, show = ::daylightSaving),
            ),
        ),
        // Downlink / Uplink NAS Transport: an SMS over SGs.
        0x62 to Message(listOf(smsContainer)),
        0x63 to Message(listOf(smsContainer)),
        // Downlink / Uplink Generic NAS Transport (TS 24.301 §8.2.30–8.2.31): LPP or LCS container.
        0x68 to Message(
            listOf(
                Element("genericMessageContainerType", Form.V, 1, show = { name, b ->
                    val value = u8(b, 0)
                    leaf(name, when (value) { 1 -> "1 (LPP)"; 2 -> "2 (LCS)"; else -> value.toString() })
                }),
                Element("genericMessageContainer", Form.LVE),
            ),
            mapOf(0x65 to Element("additionalInformation", Form.TLV)),
        ),
        0x69 to Message(
            listOf(
                Element("genericMessageContainerType", Form.V, 1, show = { name, b ->
                    val value = u8(b, 0)
                    leaf(name, when (value) { 1 -> "1 (LPP)"; 2 -> "2 (LCS)"; else -> value.toString() })
                }),
                Element("genericMessageContainer", Form.LVE),
            ),
            mapOf(0x65 to Element("additionalInformation", Form.TLV)),
        ),
    )

    /** Detach differs by direction: the UE identifies itself, the network may give a cause. */
    private val DETACH_FROM_UE = Message(
        listOf(
            Halves("detachType", { value -> listOf("", "EPS detach", "IMSI detach", "combined EPS/IMSI detach").getOrElse(value and 7) { (value and 7).toString() } + if (value and 8 != 0) ", switch off" else "" }, "nasKeySetIdentifier", keySet),
            Element("epsMobileIdentity", Form.LV, show = ::epsIdentity),
        ),
    )
    private val DETACH_FROM_NETWORK = Message(
        listOf(Halves("detachType", half(listOf("", "re-attach required", "re-attach not required", "IMSI detach")), null)),
        mapOf(0x53 to Element("emmCause", Form.TV, 2, cause(EMM_CAUSES))),
    )

    private val bearerOptions = mapOf(
        0x5D to Element("transactionIdentifier", Form.TLV, show = NasGsm::linkedTi), 0x30 to Element("negotiatedQos", Form.TLV, show = NasGsm::qos), 0x32 to Element("negotiatedLlcSapi", Form.TV, 2, NasGsm::sapi),
        0x8 to Element("radioPriority", Form.HALF), 0x34 to Element("packetFlowIdentifier", Form.TLV, show = NasGsm::packetFlow), 0x5E to Element("apnAmbr", Form.TLV, show = ::ambr),
        0x58 to Element("esmCause", Form.TV, 2, cause(ESM_CAUSES)), 0x27 to pcoDown, 0xB to Element("connectivityType", Form.HALF),
        0xC to Element("wlanOffloadIndication", Form.HALF), 0x33 to Element("nbifomContainer", Form.TLV), 0x66 to Element("headerCompressionConfiguration", Form.TLV),
        0x9 to Element("controlPlaneOnlyIndication", Form.HALF), 0x7B to epcoDown, 0x6E to Element("servingPlmnRateControl", Form.TLV, show = ::servingPlmnRateControl),
        0x5F to Element("extendedApnAmbr", Form.TLV, show = ::extendedApnAmbr), 0x5C to Element("extendedEpsQos", Form.TLV, show = ::extendedQos),
    )

    /** Bearer resource requests and their rejects (§8.3.7–8.3.10): the traffic to carry and its QoS. */
    private val trafficFlowAggregate = Element("trafficFlowAggregate", Form.LV, show = NasGsm::trafficFlowTemplate)
    private val resourceRequestOptions = mapOf(
        0x27 to pco, 0xC to Element("deviceProperties", Form.HALF), 0x33 to Element("nbifomContainer", Form.TLV), 0x7B to epco,
    )
    private val resourceRejectOptions = mapOf(
        0x27 to pcoDown, 0x37 to Element("backOffTimerValue", Form.TLV, show = ::timer3), 0x6B to Element("reAttemptIndicator", Form.TLV),
        0x33 to Element("nbifomContainer", Form.TLV), 0x7B to epcoDown,
    )

    /**
     * The rest of the attach that a Qualcomm modem logs after the nested ESM message (0xB0E2/0xB0E3): the network's
     * default bearer request is followed by the attach accept's GUTI, EMM cause, emergency numbers…; the phone's PDN
     * connectivity request by the attach request's IEs.
     */
    private val ESM_TAILS: Map<Int, Pair<String, Map<Int, Element>>> = mapOf(0xC1 to ("attachAcceptRest" to networkOptions), 0xD0 to ("attachRequestRest" to ueOptions))

    private val ESM: Map<Int, Message> = mapOf(
        0xC1 to Message(listOf(Element("epsQos", Form.LV, show = ::qos), Element("accessPointName", Form.LV, show = ::apn), Element("pdnAddress", Form.LV, show = ::pdnAddress)), bearerOptions),
        0xC2 to Message(emptyList(), mapOf(0x27 to pco, 0x7B to epco)),
        0xC3 to Message(listOf(esmCause), mapOf(0x27 to pco, 0x7B to epco)),
        0xC5 to Message(listOf(Halves("linkedEpsBearerIdentity", spare, null), Element("epsQos", Form.LV, show = ::qos), Element("trafficFlowTemplate", Form.LV, show = NasGsm::trafficFlowTemplate)), bearerOptions),
        0xC6 to Message(emptyList(), mapOf(0x27 to pco, 0x33 to Element("nbifomContainer", Form.TLV), 0x7B to epco)),
        0xC7 to Message(listOf(esmCause), mapOf(0x27 to pco, 0x7B to epco)),
        0xC9 to Message(emptyList(), bearerOptions + mapOf(0x5B to Element("newEpsQos", Form.TLV, show = ::qos), 0x36 to Element("trafficFlowTemplate", Form.TLV, show = NasGsm::trafficFlowTemplate), 0x30 to Element("newQos", Form.TLV, show = NasGsm::qos))),
        0xCA to Message(emptyList(), mapOf(0x27 to pco, 0x33 to Element("nbifomContainer", Form.TLV), 0x7B to epco)),
        0xCB to Message(listOf(esmCause), mapOf(0x27 to pco, 0x7B to epco)),
        0xCD to Message(listOf(esmCause), mapOf(0x27 to pcoDown, 0x37 to Element("t3396Value", Form.TLV, show = ::timer3), 0xC to Element("wlanOffloadIndication", Form.HALF), 0x7B to epcoDown)),
        0xCE to Message(emptyList(), mapOf(0x27 to pco, 0x7B to epco)),
        0xD0 to Message(
            listOf(Halves("requestType", half(listOf("", "initial request", "handover", "", "emergency")), "pdnType", half(listOf("", "IPv4", "IPv6", "IPv4v6", "", "non-IP")))),
            mapOf(0xD to Element("esmInformationTransferFlag", Form.HALF), 0x28 to Element("accessPointName", Form.TLV, show = ::apn), 0x27 to pco, 0xC to Element("deviceProperties", Form.HALF), 0x33 to Element("nbifomContainer", Form.TLV), 0x66 to Element("headerCompressionConfiguration", Form.TLV), 0x7B to epco),
        ),
        0xD1 to Message(listOf(esmCause), mapOf(0x27 to pcoDown, 0x37 to Element("backOffTimerValue", Form.TLV, show = ::timer3), 0x6B to Element("reAttemptIndicator", Form.TLV), 0x7B to epcoDown)),
        0xD2 to Message(listOf(Halves("linkedEpsBearerIdentity", spare, null)), mapOf(0x27 to pco, 0x7B to epco)),
        0xD3 to Message(listOf(esmCause), mapOf(0x27 to pcoDown, 0x7B to epcoDown)),
        0xD4 to Message(listOf(Halves("linkedEpsBearerIdentity", spare, null), trafficFlowAggregate, Element("requiredTrafficFlowQos", Form.LV, show = ::qos)), resourceRequestOptions),
        0xD5 to Message(listOf(esmCause), resourceRejectOptions),
        0xD6 to Message(
            listOf(Halves("epsBearerIdentityForPacketFilter", spare, null), trafficFlowAggregate),
            resourceRequestOptions + mapOf(
                0x5B to Element("requiredTrafficFlowQos", Form.TLV, show = ::qos), 0x58 to Element("esmCause", Form.TV, 2, cause(ESM_CAUSES)),
                0x66 to Element("headerCompressionConfiguration", Form.TLV),
            ),
        ),
        0xD7 to Message(listOf(esmCause), resourceRejectOptions),
        0xD9 to Message(emptyList()),
        0xDA to Message(emptyList(), mapOf(0x28 to Element("accessPointName", Form.TLV, show = ::apn), 0x27 to pco, 0x7B to epco)),
        0xDB to Message(listOf(Element("notificationIndicator", Form.LV))),
        0xE8 to Message(listOf(esmCause)),
    )

    // ── Message ───────────────────────────────────────────────────────────

    /** [uplink] distinguishes UE from network detach; null if unknown. */
    fun decode(message: ByteArray, uplink: Boolean?, trace: NasTrace? = null): AsnNode? {
        if (message.isEmpty()) return null
        val first = u8(message, 0)
        val parts = ArrayList<AsnNode>()
        if (first and 0x0F == 0x02) {
            if (message.size < 3) return null
            val type = u8(message, 2)
            parts += leaf("protocolDiscriminator", "EPS session management")
            parts += leaf("epsBearerIdentity", (first shr 4).toString())
            parts += leaf("procedureTransactionIdentity", u8(message, 1).toString())
            parts += leaf("messageType", "0x%02x".format(type))
            body(parts, message, 3, ESM[type], trace, ESM_TAILS[type])
            return AsnNode("ESM", null, parts)
        }
        if (first and 0x0F != 0x07) return null
        parts += leaf("protocolDiscriminator", "EPS mobility management")
        val security = first shr 4
        parts += leaf("securityHeaderType", if (security == 12) "service request" else SECURITY.getOrElse(security) { security.toString() })
        when {
            security == 12 -> {
                // Short form: KSI and sequence number in one octet, then two octets of MAC.
                if (message.size >= 4) {
                    parts += leaf("nasKeySetIdentifier", (u8(message, 1) shr 5).toString())
                    parts += leaf("sequenceNumber", (u8(message, 1) and 0x1F).toString())
                    parts += leaf("messageAuthenticationCode", AsnSchema.hex(message.copyOfRange(2, 4)))
                    trace?.element("messageAuthenticationCode", 2, 2)
                    trace?.end(4)
                    trace?.done()
                }
            }
            security == 0 -> {
                if (message.size < 2) return null
                val type = u8(message, 1)
                parts += leaf("messageType", "0x%02x".format(type))
                val layout = if (type == 0x45) (if (uplink == false) DETACH_FROM_NETWORK else DETACH_FROM_UE) else EMM[type]
                body(parts, message, 2, layout, trace)
            }
            else -> {
                if (message.size < 6) return null
                parts += leaf("messageAuthenticationCode", AsnSchema.hex(message.copyOfRange(1, 5)))
                parts += leaf("sequenceNumber", u8(message, 5).toString())
                trace?.element("messageAuthenticationCode", 1, 4)
                trace?.end(6)
                // Integrity only: the inner message is readable; ciphered, it is not. It is a plain message (§9.7).
                val plain = message.size > 6 && (u8(message, 6) == 0x07 || u8(message, 6) and 0x0F == 0x02)
                val inner = if ((security == 1 || security == 3) && plain) decode(message.copyOfRange(6, message.size), uplink, trace?.shifted(6)) else null
                if (inner == null) trace?.done()
                if (inner != null) parts += AsnNode("message", null, inner.children) else parts += leaf("ciphered", AsnSchema.hex(message.copyOfRange(6, message.size)))
            }
        }
        return AsnNode("EMM", null, parts)
    }

    private val SECURITY = listOf("plain", "integrity protected", "integrity protected and ciphered", "integrity protected, new security context", "integrity protected and ciphered, new security context")

    /**
     * [tail]: name and IEs of what may follow a nested message in the log (an attach's ESM message, which Qualcomm logs
     * followed by the rest of the attach). From the first IE this message doesn't have, the rest is read as the tail's.
     */
    internal fun body(parts: MutableList<AsnNode>, message: ByteArray, from: Int, layout: Message?, trace: NasTrace? = null, tail: Pair<String, Map<Int, Element>>? = null) {
        var at = from
        trace?.end(at)
        if (layout == null) {
            if (at < message.size) parts += leaf("informationElements", AsnSchema.hex(message.copyOfRange(at, message.size)))
            trace?.done()
            return
        }
        fun cut(length: Int): ByteArray? = if (at + length <= message.size) message.copyOfRange(at, at + length).also { at += length } else null
        fun told(name: String, value: ByteArray) {
            trace?.element(name, at - value.size, value.size)
            trace?.end(at)
        }
        fun toldHalf(name: String, upper: Boolean) {
            trace?.half(name, at - 1, upper)
            trace?.end(at)
        }
        for (part in layout.mandatory) {
            when (part) {
                is Halves -> {
                    val octet = cut(1) ?: return
                    parts += leaf(part.low, part.showLow(u8(octet, 0) and 0x0F))
                    toldHalf(part.low, upper = false)
                    if (part.high != null) parts += leaf(part.high, part.showHigh(u8(octet, 0) shr 4))
                    toldHalf(part.high.orEmpty(), upper = true)
                }
                is Element -> {
                    val length = when (part.form) {
                        Form.LV -> u8(cut(1) ?: return, 0)
                        Form.LVE -> (cut(2) ?: return).let { (u8(it, 0) shl 8) or u8(it, 1) }
                        else -> part.size
                    }
                    val value = cut(length) ?: return
                    parts += show(part, value)
                    told(part.name, value)
                }
            }
        }
        // Optional IEs by IEI: the high nibble alone for half-octet IEs, the whole octet for type-only IEs.
        while (at < message.size) {
            val identifier = u8(message, at)
            val flag = layout.optional[identifier]?.takeIf { it.form == Form.T }
            if (flag != null) {
                parts += leaf(flag.name, "present")
                at++
                trace?.end(at)
                continue
            }
            val short = layout.optional[identifier shr 4]?.takeIf { it.form == Form.HALF && identifier and 0x80 != 0 }
            if (short != null) {
                parts += leaf(short.name, short.half(identifier and 0x0F))
                at++
                toldHalf(short.name, upper = false)
                continue
            }
            if (tail != null && layout.optional[identifier] == null && layout.optional[identifier shr 4]?.form != Form.HALF &&
                (tail.second[identifier] != null || identifier and 0x80 != 0 && tail.second[identifier shr 4]?.form == Form.HALF)
            ) {
                val rest = ArrayList<AsnNode>()
                try {
                    body(rest, message, at, Message(emptyList(), tail.second), trace)
                } finally {
                    parts += AsnNode(tail.first, null, rest)
                }
                return
            }
            val element = layout.optional[identifier]
            at++
            when (element?.form) {
                Form.TV -> (cut(element.size - 1) ?: return).let { value ->
                    parts += show(element, value)
                    told(element.name, value)
                }
                Form.TLVE -> {
                    val length = (cut(2) ?: return).let { (u8(it, 0) shl 8) or u8(it, 1) }
                    val value = cut(length) ?: return
                    parts += show(element, value)
                    told(element.name, value)
                }
                Form.TLV -> (cut(u8(cut(1) ?: return, 0)) ?: return).let { value ->
                    parts += show(element, value)
                    told(element.name, value)
                }
                else -> {
                    // Unknown IEI: a one-octet IE if its top bit is set, else one with a length.
                    if (identifier and 0x80 != 0) {
                        parts += leaf("element 0x%x-".format(identifier shr 4), (identifier and 0x0F).toString())
                        toldHalf("", upper = false)
                    } else {
                        val value = cut(u8(cut(1) ?: return, 0)) ?: return
                        parts += leaf("element 0x%02x".format(identifier), AsnSchema.hex(value))
                        told("", value)
                    }
                }
            }
        }
        trace?.done()
    }

    private fun show(element: Element, value: ByteArray): AsnNode = try {
        element.show(element.name, value)
    } catch (_: RuntimeException) {
        raw(element.name, value)
    }
}
