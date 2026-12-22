package com.efira.app.modem

/** The 5G-GUTI the network assigned, split into its parts. */
data class NrGuti(val mcc: String, val mnc: String, val amfRegion: Int, val amfSet: Int, val amfPointer: Int, val tmsi: Long) {
    /** AMF region, set and pointer in hex: "C3 220 1A". */
    val amf: String get() = "%02X %03X %02X".format(amfRegion, amfSet, amfPointer)

    /** 5G-TMSI in hex: "E6D7F1D0". */
    val tmsiHex: String get() = "%08X".format(tmsi)
}

/** One 5G QoS flow inside a PDU session (TS 24.501 §9.11.4.12, IE 0x79). */
data class NrQosFlow(
    val qfi: Int,
    val fiveQi: Int? = null,
    val gfbrDown: String? = null,
    val gfbrUp: String? = null,
    val mfbrDown: String? = null,
    val mfbrUp: String? = null,
    val default: Boolean = false,
)

/** A 5G PDU session as set up by the network. */
class PduSession(
    val identity: Int,
    /** 5QI of the session's default QoS flow. */
    val fiveQi: Int?,
    val dnn: String?,
    val ipv4: String?,
    /** The assigned IPv6 interface identifier: "270e:e4b1:14c9:43de". */
    val ipv6: String?,
    val ambrDown: String?,
    val ambrUp: String?,
    /** Network slice type (SST) and differentiator (SD, hex), if given. */
    val sst: Int?,
    val sd: String?,
    /** P-CSCF addresses from the session's extended PCO. */
    val pcscf: List<String> = emptyList(),
    /** All authorized QoS flows of this PDU session (TS 24.501 §9.11.4.12), ordered by QFI. */
    val qosFlows: List<NrQosFlow> = emptyList(),
)

/**
 * Minimal 5G NAS parsing (TS 24.501): the 5G-GUTI from a Registration Accept or Configuration Update Command, and from
 * a PDU Session Establishment Accept the default flow's 5QI, DNN, addresses, session AMBR and slice. Plain messages
 * only; protected ones are read when the modem logs them deciphered.
 */
internal object Nas5g {
    const val MM = 0x7E
    const val SM = 0x2E

    /**
     * Optional IEs from [from] on, IEI to contents. Half-octet IEIs (8–F) take one byte, 7x IEIs have a two-byte
     * length, [tv2] IEIs one value byte.
     */
    fun ies(m: ByteArray, from: Int, tv2: Set<Int> = emptySet()): Map<Int, ByteArray> {
        val out = HashMap<Int, ByteArray>()
        var at = from
        while (at < m.size) {
            val iei = m[at].toInt() and 0xFF
            when {
                iei >= 0x80 -> at += 1
                iei in tv2 -> {
                    if (at + 2 > m.size) break
                    out.putIfAbsent(iei, m.copyOfRange(at + 1, at + 2))
                    at += 2
                }
                iei in 0x70..0x7F -> {
                    if (at + 3 > m.size) break
                    val length = ((m[at + 1].toInt() and 0xFF) shl 8) or (m[at + 2].toInt() and 0xFF)
                    if (at + 3 + length > m.size) break
                    out.putIfAbsent(iei, m.copyOfRange(at + 3, at + 3 + length))
                    at += 3 + length
                }
                else -> {
                    if (at + 2 > m.size) break
                    val length = m[at + 1].toInt() and 0xFF
                    if (at + 2 + length > m.size) break
                    out.putIfAbsent(iei, m.copyOfRange(at + 2, at + 2 + length))
                    at += 2 + length
                }
            }
        }
        return out
    }

    /** The 5GS mobile identity (IE 0x77) when it is a 5G-GUTI: PLMN, AMF region, set and pointer, 5G-TMSI. */
    fun guti(ie: ByteArray?): NrGuti? {
        if (ie == null || ie.size < 11 || ie[0].toInt() and 0x07 != 2) return null
        fun digit(byte: Int, high: Boolean) = ((ie[byte].toInt() and 0xFF) shr (if (high) 4 else 0)) and 0x0F
        val mcc = listOf(digit(1, false), digit(1, true), digit(2, false))
        val mnc = listOf(digit(3, false), digit(3, true), digit(2, true)).filter { it != 0x0F }
        if (mcc.any { it > 9 } || mnc.size < 2 || mnc.any { it > 9 }) return null
        val set = ((ie[5].toInt() and 0xFF) shl 2) or ((ie[6].toInt() and 0xFF) ushr 6)
        val tmsi = (7 until 11).fold(0L) { sum, at -> (sum shl 8) or (ie[at].toLong() and 0xFF) }
        return NrGuti(mcc.joinToString(""), mnc.joinToString(""), ie[4].toInt() and 0xFF, set, ie[6].toInt() and 0x3F, tmsi)
    }

    /** A plain 5GMM message's type; null for a protected one or another protocol. */
    fun mmType(m: ByteArray): Int? =
        if (m.size >= 3 && m[0].toInt() and 0xFF == MM && m[1].toInt() and 0x0F == 0) m[2].toInt() and 0xFF else null

    /** The 5G-GUTI in a Registration Accept (after its result IE) or a Configuration Update Command. */
    fun gutiOf(m: ByteArray): NrGuti? = when (mmType(m)) {
        0x42 -> if (m.size > 3) guti(ies(m, 4 + (m[3].toInt() and 0xFF))[0x77]) else null
        0x54 -> guti(ies(m, 3)[0x77])
        else -> null
    }

    /** The 5GSM message a DL NAS Transport carries (payload container type 1, N1 SM information). */
    fun carried(m: ByteArray): ByteArray? {
        if (mmType(m) != 0x68 || m.size < 6 || m[3].toInt() and 0x0F != 1) return null
        val length = ((m[4].toInt() and 0xFF) shl 8) or (m[5].toInt() and 0xFF)
        return if (6 + length <= m.size) m.copyOfRange(6, 6 + length) else null
    }

    /**
     * Parses a PDU Session Establishment Accept: PDU session identity, PTI, message type, PDU session type and SSC
     * mode, authorized QoS rules (two-byte length), session AMBR (one-byte length), then optional IEs: 0x29 PDU
     * address, 0x22 slice, 0x79 QoS flow descriptions, 0x25 DNN.
     */
    fun accepted(m: ByteArray): PduSession? {
        if (m.size < 8 || m[0].toInt() and 0xFF != SM || m[3].toInt() and 0xFF != 0xC2) return null
        val rulesLength = ((m[5].toInt() and 0xFF) shl 8) or (m[6].toInt() and 0xFF)
        val ambrAt = 7 + rulesLength
        if (ambrAt >= m.size) return null
        val ambrLength = m[ambrAt].toInt() and 0xFF
        if (ambrAt + 1 + ambrLength > m.size) return null
        val ambr = m.copyOfRange(ambrAt + 1, ambrAt + 1 + ambrLength)
        val ies = ies(m, ambrAt + 1 + ambrLength, tv2 = setOf(0x59, 0x56))
        val defaultFlow = defaultQfi(m.copyOfRange(7, ambrAt))
        val qosFlows = applyFlowOps(emptyList(), flowOps(ies[0x79]), defaultFlow)
        val address = ies[0x29]
        val type = address?.firstOrNull()?.toInt()?.and(0x07)
        val slice = ies[0x22]
        return PduSession(
            identity = m[1].toInt() and 0xFF,
            fiveQi = (defaultFlow?.let { q -> qosFlows.firstOrNull { it.qfi == q }?.fiveQi } ?: qosFlows.firstOrNull()?.fiveQi),
            dnn = ies[0x25]?.let(::labels),
            ipv4 = when (type) {
                1 -> address.takeIf { it.size >= 5 }?.let { ipv4(it, 1) }
                3 -> address.takeIf { it.size >= 13 }?.let { ipv4(it, 9) }
                else -> null
            },
            ipv6 = if ((type == 2 || type == 3) && address.size >= 9) interfaceId(address, 1) else null,
            ambrDown = ambr.takeIf { it.size >= 3 }?.let { rate(it[0].toInt() and 0xFF, u16(it, 1)) },
            ambrUp = ambr.takeIf { it.size >= 6 }?.let { rate(it[3].toInt() and 0xFF, u16(it, 4)) },
            sst = slice?.firstOrNull()?.toInt()?.and(0xFF),
            sd = slice?.takeIf { it.size >= 4 }?.copyOfRange(1, 4)?.joinToString("") { "%02X".format(it) },
            pcscf = Pco.pcscf(ies[0x7B]),
            qosFlows = qosFlows,
        )
    }

    /** Changes carried by a PDU Session Modification Command (0xCB): session AMBR (0x2A), QoS flow ops (0x79), default QFI (0x7A). */
    internal data class Modification(
        val ambrDown: String?,
        val ambrUp: String?,
        val flowOps: List<FlowOp>,
        val defaultQfi: Int?,
    )

    internal data class FlowOp(val op: Int, val flow: NrQosFlow)

    /** Parses a PDU Session Modification Command (0xCB); null if it carries neither AMBR nor QoS flow updates. */
    fun modified(m: ByteArray): Modification? {
        if (m.size < 4 || m[0].toInt() and 0xFF != SM || m[3].toInt() and 0xFF != 0xCB) return null
        val ies = ies(m, 4, tv2 = setOf(0x59, 0x56))
        val ambr = ies[0x2A]?.takeIf { it.size >= 6 }
        val down = ambr?.let { rate(it[0].toInt() and 0xFF, u16(it, 1)) }
        val up = ambr?.let { rate(it[3].toInt() and 0xFF, u16(it, 4)) }
        val ops = flowOps(ies[0x79])
        val defQfi = ies[0x7A]?.let(::defaultQfi)
        if (down == null && up == null && ops.isEmpty()) return null
        return Modification(down, up, ops, defQfi)
    }

    /** Applies create (1), delete (2), and modify (3) QoS flow operations to [existing], returning flows ordered by QFI. */
    internal fun applyFlowOps(existing: List<NrQosFlow>, ops: List<FlowOp>, defaultQfi: Int? = null): List<NrQosFlow> {
        val map = LinkedHashMap<Int, NrQosFlow>()
        for (f in existing) map[f.qfi] = if (defaultQfi != null) f.copy(default = f.qfi == defaultQfi) else f
        for ((op, incoming) in ops) {
            val isDefault = defaultQfi?.let { it == incoming.qfi } ?: map[incoming.qfi]?.default ?: false
            when (op) {
                2 -> map.remove(incoming.qfi)
                3 -> {
                    val prev = map[incoming.qfi]
                    map[incoming.qfi] = if (prev == null) incoming.copy(default = isDefault) else NrQosFlow(
                        qfi = incoming.qfi,
                        fiveQi = incoming.fiveQi ?: prev.fiveQi,
                        gfbrDown = incoming.gfbrDown ?: prev.gfbrDown,
                        gfbrUp = incoming.gfbrUp ?: prev.gfbrUp,
                        mfbrDown = incoming.mfbrDown ?: prev.mfbrDown,
                        mfbrUp = incoming.mfbrUp ?: prev.mfbrUp,
                        default = isDefault,
                    )
                }
                else -> map[incoming.qfi] = incoming.copy(default = isDefault)
            }
        }
        return map.values.sortedBy { it.qfi }
    }

    /**
     * QFI of the default QoS rule. Rule layout: identity, two-byte length, operation / default / filter count, filters,
     * precedence, QFI.
     */
    private fun defaultQfi(rules: ByteArray): Int? {
        var at = 0
        while (at + 3 <= rules.size) {
            val length = u16(rules, at + 1)
            val end = at + 3 + length
            if (end > rules.size || length < 1) break
            val head = rules[at + 3].toInt() and 0xFF
            var cursor = at + 4
            repeat(head and 0x0F) {
                if (cursor + 2 > end) return null
                cursor += 2 + (rules[cursor + 1].toInt() and 0xFF)
            }
            if (head and 0x10 != 0 && cursor + 1 < end) return rules[cursor + 1].toInt() and 0x3F
            at = end
        }
        return null
    }

    /** QoS flow descriptions (TS 24.501 §9.11.4.12): QFI, operation code (1 create, 2 delete, 3 modify) and parameters. */
    private fun flowOps(ie: ByteArray?): List<FlowOp> {
        if (ie == null) return emptyList()
        val out = ArrayList<FlowOp>()
        var at = 0
        while (at + 3 <= ie.size) {
            val qfi = ie[at].toInt() and 0x3F
            val op = (ie[at + 1].toInt() ushr 5) and 0x07
            val nParams = ie[at + 2].toInt() and 0x3F
            var cursor = at + 3
            var fiveQi: Int? = null
            var gfbrUp: String? = null
            var gfbrDown: String? = null
            var mfbrUp: String? = null
            var mfbrDown: String? = null
            for (i in 0 until nParams) {
                if (cursor + 2 > ie.size) return out
                val id = ie[cursor].toInt() and 0xFF
                val length = ie[cursor + 1].toInt() and 0xFF
                val start = cursor + 2
                if (start + length > ie.size) return out
                when (id) {
                    0x01 -> if (length >= 1) fiveQi = ie[start].toInt() and 0xFF
                    0x02 -> if (length >= 3) gfbrUp = rate(ie[start].toInt() and 0xFF, u16(ie, start + 1))
                    0x03 -> if (length >= 3) gfbrDown = rate(ie[start].toInt() and 0xFF, u16(ie, start + 1))
                    0x04 -> if (length >= 3) mfbrUp = rate(ie[start].toInt() and 0xFF, u16(ie, start + 1))
                    0x05 -> if (length >= 3) mfbrDown = rate(ie[start].toInt() and 0xFF, u16(ie, start + 1))
                }
                cursor = start + length
            }
            out += FlowOp(op, NrQosFlow(qfi, fiveQi, gfbrDown, gfbrUp, mfbrDown, mfbrUp))
            at = cursor
        }
        return out
    }

    private fun labels(ie: ByteArray): String? {
        val parts = ArrayList<String>()
        var at = 0
        while (at < ie.size) {
            val length = ie[at].toInt() and 0xFF
            if (length == 0 || at + 1 + length > ie.size) break
            parts += String(ie, at + 1, length, Charsets.US_ASCII)
            at += 1 + length
        }
        return parts.joinToString(".").ifEmpty { null }
    }

    private fun ipv4(b: ByteArray, at: Int) = (at until at + 4).joinToString(".") { (b[it].toInt() and 0xFF).toString() }

    private fun interfaceId(b: ByteArray, at: Int) = (0 until 4).joinToString(":") { Integer.toHexString(u16(b, at + it * 2)) }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    /**
     * Formats a session AMBR like the LTE sessions: "4000 Mbps", "1.024 Mbps", "384 Kbps". The unit (TS 24.501
     * 9.11.4.14) is 1 Kbps × 4ⁿ in five steps per scale (Kbps, Mbps, Gbps, Tbps, Pbps).
     */
    fun rate(unit: Int, value: Int): String? {
        if (unit !in 1..25 || value <= 0) return null
        var kbps = value.toDouble() * (1L shl (2 * ((unit - 1) % 5)))
        repeat((unit - 1) / 5) { kbps *= 1000 }
        return com.efira.app.modem.asn1.NasLte.rate(kbps)
    }
}
