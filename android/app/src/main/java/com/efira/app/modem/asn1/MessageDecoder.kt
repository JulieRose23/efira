package com.efira.app.modem.asn1

import com.efira.app.modem.SipText
import com.efira.app.modem.mtk.MtkSignal
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import java.io.InputStream

/**
 * Decodes a signalling message into a field tree. RRC uses schemas generated from 3GPP's ASN.1 (36.331, 38.331;
 * `assets/asn1`, see tools/asn1); messages nested in octet strings (an NR reconfiguration inside an LTE one, UE
 * capabilities, NAS) are decoded in place. NAS is octet-based, not ASN.1 (Nas.kt). 2G RR (TS 44.018) and RLC/MAC
 * (TS 44.060) go through GsmRrTree and RlcMacTree, 2G/3G NAS (TS 24.008) through NasGsm.
 *
 * Schemas load on first use (a few tens of ms): call from a background thread.
 */
class MessageDecoder(private val open: (String) -> InputStream) {
    internal val lte by lazy { AsnSchema.load(open("asn1/lte-rrc.schema")) }
    internal val nr by lazy { AsnSchema.load(open("asn1/nr-rrc.schema")) }
    internal val umts by lazy { AsnSchema.load(open("asn1/umts-rrc.schema")) }
    internal val lpp by lazy { AsnSchema.load(open("asn1/lpp.schema")) }
    internal val ulp by lazy { AsnSchema.load(open("asn1/ulp.schema")) }

    /**
     * Null if the message can't be decoded (channel not given by the log, bytes not matching). System information
     * reassembled from this and earlier segments (BroadcastJoiner) follows the message's own fields.
     */
    fun decode(message: L3Message): AsnNode? = alone(message)?.let { tree ->
        val joined = message.joined.mapNotNull(::joined)
        if (joined.isEmpty()) tree else AsnNode(tree.name, tree.value, tree.children + AsnNode("assembledSystemInformation", null, joined))
    }

    /**
     * An LTE or NR message's UE capability containers as sent: RAT ("eutra", "nr", "eutra-nr"…) and the container's
     * bytes, in the message's order. Empty for a message without any or one that doesn't decode.
     */
    fun capabilityContainers(message: L3Message): List<Pair<String, ByteArray>> {
        val type = message.asnType ?: return emptyList()
        val tree = try {
            when (message.layer) {
                L3Layer.LTE_RRC -> lte.decode(type, message.pdu)
                L3Layer.NR_RRC -> nr.decode(type, message.pdu)
                else -> return emptyList()
            }
        } catch (_: AsnFailure) {
            return emptyList()
        }
        val out = ArrayList<Pair<String, ByteArray>>()
        fun walk(node: AsnNode) {
            val rat = node.children.firstOrNull { it.name == "rat-Type" }?.value
            val container = node.children.firstOrNull { it.name == "ueCapabilityRAT-Container" || it.name == "ue-CapabilityRAT-Container" }?.value
            if (rat != null && container != null) {
                (if (container.isEmpty()) ByteArray(0) else bytes(container))?.let { out += rat to it }
                return
            }
            node.children.forEach(::walk)
        }
        walk(tree)
        return out
    }

    /**
     * Decodes a reassembled block: a 3G SIB by its type, a 2G BCCH message as RR, a PBCCH one as RLC/MAC. A 3G block
     * must decode to its end with only zeros after it: a modem that doesn't say which cell a BCH block is from
     * (Shannon) may mix a neighbour's segment into the serving cell's, and such a mix is rejected.
     */
    private fun joined(block: JoinedBlock): AsnNode? {
        val tree = when (block.type) {
            "BCCH" -> GsmRrTree.decode(block.bytes, null, false)
            "PBCCH" -> RlcMacTree.decode(block.bytes, false)
            else -> sibType(block.type)?.let { umts.decodePadded(it, block.bytes) }?.let { expandUmts(it, false) }
        } ?: return null
        return AsnNode(block.type, null, listOf(AsnNode("pieces", block.pieces.toString(), emptyList())) + tree.children)
    }

    private fun alone(message: L3Message): AsnNode? = try {
        when (message.layer) {
            // "MIB" on Qualcomm: the modem's own MIB log, as fields.
            L3Layer.LTE_RRC -> if (message.asnType == L3.MIB_LOG_TYPE) L3.mibLogFields(message.pdu)
            else message.asnType?.let { expand(lte.decode(it, message.pdu), nrSide = false) }
            L3Layer.NR_RRC -> if (message.asnType == MtkSignal.PAGING_EVENT) MtkSignal.pagingFields(message.pdu)
            else (message.asnType?.let { nr.decode(it, message.pdu) } ?: nrPiece(message.pdu))?.let { expand(it, nrSide = true) }
            // Logged after a security header: the header's fields, then the message under "message" (Nas.secured).
            L3Layer.LTE_EMM, L3Layer.LTE_ESM -> Nas.lte(message.pdu, message.uplink)
                ?.let { tree -> message.security?.let { Nas.secured(it, tree, lte = true, message.uplink) } ?: tree }?.let(::expandNas)
            L3Layer.NR_MM, L3Layer.NR_SM -> Nas.nr(message.pdu)
                ?.let { tree -> message.security?.let { Nas.secured(it, tree, lte = false, message.uplink) } ?: tree }?.let(::expandNas)
            L3Layer.SIP -> sip(message.pdu)
            // 2G: RR and packet-channel RLC/MAC control messages, by octets and CSN.1 bits.
            L3Layer.GSM_RR -> GsmRrTree.decode(message.pdu, message.channel, message.uplink)
            L3Layer.GSM_RMAC -> RlcMacTree.decode(message.pdu, message.uplink == true)
            // 2G/3G NAS (TS 24.008): PS mobility and sessions, CS mobility and calls.
            L3Layer.GMM, L3Layer.GSM_SM, L3Layer.GSM_MM, L3Layer.GSM_CC, L3Layer.SMS, L3Layer.SS -> NasGsm.decode(message.pdu, message.uplink)
            // 3G RRC (TS 25.331, like LTE and NR): a channel message or an SI block the modem reassembled itself; NAS
            // in direct transfers and whole SI blocks in BCH messages are decoded in place.
            L3Layer.UMTS_RRC -> when {
                message.name == L3.UMTS_EXTENSION_SIB || message.name.startsWith("SysInfoType (") ->
                    umtsExtensionSib(message.pdu)?.let { expandUmts(it, message.uplink) }
                message.name == "System Information Container" -> umtsSystemInformationContainer(message.pdu)?.let { expandUmts(it, message.uplink) }
                else -> umtsType(message)?.let { expandUmts(umts.decode(it, message.pdu), message.uplink) }
            }
            L3Layer.CDMA_1X -> if (com.efira.app.modem.sec.SdmRaw.isSignal(message.log)) shannonCdma1xTree(message) else Cdma1xTree.decode(message.pdu, message.channel, message.uplink)
            L3Layer.EVDO -> EvdoTree.decode(message.pdu, message.channel, message.uplink)
            L3Layer.LPP -> lpp.decode(message.asnType ?: "LPP-Message", message.pdu)
            L3Layer.ULP -> expandUlp(ulp.decode(message.asnType ?: "ULP-PDU", message.pdu))
            L3Layer.PC5_RRC -> decodePc5(message)
        }
    } catch (_: AsnFailure) {
        null
    }

    private fun decodePc5(message: L3Message): AsnNode? {
        val type = message.asnType ?: return null
        val nrPc5 = message.channel == "SBCCH-SL-BCH-NR" || message.channel == "SCCH-NR" || type == "SCCH-Message" ||
            type.endsWith("Sidelink") || type.contains("Sidelink-") || type.contains("NR-")
        return if (nrPc5) expand(nr.decode(type, message.pdu), nrSide = true) else lte.decode(type, message.pdu)
    }

    /** Expands LPP containers embedded in LTE Generic NAS Transport (type 1) and 5G NAS Transport / multiplePayloads (type 3). */
    private fun expandNas(node: AsnNode): AsnNode {
        val lteLpp = node.children.firstOrNull { it.name == "genericMessageContainerType" }?.value?.startsWith("1 (") == true
        val nrLpp = node.children.firstOrNull { it.name == "payloadContainerType" }?.value?.startsWith("3 (") == true
        if (!lteLpp && !nrLpp) return AsnNode(node.name, node.value, node.children.map(::expandNas))
        return AsnNode(node.name, node.value, node.children.map { child ->
            val target = (lteLpp && child.name == "genericMessageContainer") ||
                (nrLpp && (child.name == "payloadContainer" || child.name == "payload"))
            if (target && child.children.isEmpty() && child.value != null) {
                decodeLpp(child.value)?.let { AsnNode(child.name, null, it.children) } ?: child
            } else {
                expandNas(child)
            }
        })
    }

    /** Expands LPP-Message octet strings carried inside ULP SUPL POS lPPPayload lists. */
    private fun expandUlp(node: AsnNode): AsnNode {
        if (node.name == "lPPPayload") {
            return AsnNode(node.name, node.value, node.children.map { child ->
                if (child.children.isEmpty() && child.value != null) {
                    decodeLpp(child.value)?.let { AsnNode(child.name, null, it.children) } ?: child
                } else child
            })
        }
        return if (node.children.isEmpty()) node else AsnNode(node.name, node.value, node.children.map(::expandUlp))
    }

    private fun decodeLpp(hex: String): AsnNode? {
        val data = bytes(hex) ?: return null
        return try {
            lpp.decode("LPP-Message", data)
        } catch (_: AsnFailure) {
            null
        }
    }

    /** Shannon 1x items omit MSG_TYPE from the payload; prepend the mapped C.S0005 type for full field decoding. */
    private fun shannonCdma1xTree(message: L3Message): AsnNode {
        val spec = message.asnType
        if (spec != null) {
            val sep = spec.indexOf(':')
            if (sep > 0) {
                val stdChannel = spec.substring(0, sep)
                val msgType = spec.substring(sep + 1).toIntOrNull()
                if (msgType != null) {
                    val framed = ByteArray(1 + message.pdu.size)
                    framed[0] = msgType.toByte()
                    message.pdu.copyInto(framed, 1)
                    Cdma1xTree.decode(framed, stdChannel, message.uplink)?.let { return it }
                }
            }
        }
        return shannonCdmaTree(message)
    }

    /** Fallback for Shannon 1x items whose tag is not mapped to a C.S0005 MSG_TYPE. */
    private fun shannonCdmaTree(message: L3Message): AsnNode {
        val hex = message.pdu.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        val fields = buildList {
            message.channel?.let { add(AsnNode("channel", it, emptyList())) }
            message.uplink?.let { add(AsnNode("direction", if (it) "Uplink" else "Downlink", emptyList())) }
            add(AsnNode("length", "${message.pdu.size} bytes", emptyList()))
            add(AsnNode("payload", hex, emptyList()))
        }
        return AsnNode(message.name, null, fields)
    }

    /**
     * SIP is text: start line, headers and a text body (SDP, XML), one node per line. An SMS body (TS 24.341, binary)
     * is its RP message, decoded as in CP-DATA.
     */
    private fun sip(pdu: ByteArray): AsnNode {
        fun lines(text: String) = text.split("\r\n", "\n").filter { it.isNotBlank() }.map { AsnNode(it, null, emptyList()) }
        val at = SipText.bodyAt(pdu)
        val head = String(pdu, 0, if (at >= 0) at else pdu.size, Charsets.UTF_8)
        val sms = at in 0 until pdu.size && SipText.carriesSms(head)
        val body = when {
            at < 0 || at >= pdu.size -> emptyList()
            sms -> listOf(NasGsm.relay("rpMessage", pdu.copyOfRange(at, pdu.size), null))
            else -> lines(String(pdu, at, pdu.size - at, Charsets.UTF_8))
        }
        val all = lines(head) + body
        return AsnNode(all.firstOrNull()?.name ?: "SIP", null, all.drop(1))
    }

    /**
     * 25.331's extension blocks, the commonest first. SysInfoType19 precedes SysInfoType11bis because a SIB19 with
     * eutra-FrequencyAndPriorityInfoList and v920NonCriticalExtensions starts with 011, which can also satisfy
     * SysInfoType11bis's TD-SCDMA measurementControlSysInfo-LCR branch, whereas FDD SysInfoType11bis does not match
     * SysInfoType19.
     */
    private val EXTENSION_SIBS = listOf(
        "SysInfoType19", "SysInfoType11bis", "SysInfoTypeSB3", "SysInfoType15bis", "SysInfoType15-1bis", "SysInfoType15-2bis", "SysInfoType15-3bis",
        "SysInfoType15-6", "SysInfoType15-7", "SysInfoType15-8", "SysInfoType15-2ter", "SysInfoType20", "SysInfoType21", "SysInfoType22",
        "SysInfoType15-1ter", "SysInfoType11ter", "SysInfoType23", "SysInfoType24", "SysInfoType25",
    )

    /** An unnamed 3G extension block: zero-padded to the end first, else ending in the last octet with spare tail bits. */
    private fun umtsExtensionSib(pdu: ByteArray): AsnNode? =
        EXTENSION_SIBS.firstNotNullOfOrNull { umts.decodePadded(it, pdu) }
            ?: EXTENSION_SIBS.firstNotNullOfOrNull { umts.decodeToLastOctet(it, pdu) }

    /** Schema type of an unnamed 3G extension block, for RrcMask. */
    internal fun umtsExtensionSibType(pdu: ByteArray): String? =
        EXTENSION_SIBS.firstOrNull { umts.decodePadded(it, pdu) != null }
            ?: EXTENSION_SIBS.firstOrNull { umts.decodeToLastOctet(it, pdu) != null }

    /** Decodes a 3G System-Information-Container, tolerating an unstripped leading block-type byte 68 (0x44). */
    private fun umtsSystemInformationContainer(pdu: ByteArray): AsnNode? = try {
        umts.decode("System-Information-Container", pdu)
    } catch (_: AsnFailure) {
        if (pdu.size >= 2 && (pdu[0].toInt() and 0xFF) == 68) umts.decode("System-Information-Container", pdu.copyOfRange(1, pdu.size)) else null
    }

    /** The 25.331 type of a 3G RRC message: its channel's message, or the block the modem named ("SysInfoType 3"). */
    internal fun umtsType(message: L3Message): String? {
        val name = message.name
        if (name == "MIB") return "MasterInformationBlock"
        if (name == "System Information Container") return "System-Information-Container"
        if (name.startsWith("SysInfoType ")) return name.removePrefix("SysInfoType ").takeIf { !it.startsWith("(") }?.let { "SysInfoType$it" }
        return when (message.channel) {
            "UL-CCCH", "UL-DCCH", "DL-CCCH", "DL-DCCH", "BCCH-BCH", "BCCH-FACH", "PCCH", "MCCH", "MSCH" -> "${message.channel}-Message"
            else -> null
        }
    }

    /**
     * A 3G message with nested content decoded in place: the NAS message of a direct transfer (TS 24.008), a whole SI
     * block in a BCH message (typed by the field beside it). A segmented block stays as bits.
     */
    private fun expandUmts(node: AsnNode, uplink: Boolean?): AsnNode {
        if (node.children.isEmpty()) {
            val value = node.value ?: return node
            // NAS in a 3G direct transfer; a paging response is RR (24.008 §9.1.25), decoded as 2G.
            if (node.name == "nas-Message") bytes(value)?.let { NasGsm.decode(it, uplink) ?: GsmRrTree.decode(it, null, uplink) }?.let { return AsnNode(node.name, null, it.children) }
            // LTE capability inside the 3G one (25.331 eutra-RadioAccessCapability).
            if (node.name == "ue-EUTRA-Capability") bytes(value)?.let { data ->
                try {
                    return AsnNode(node.name, null, lte.decode("UE-EUTRA-Capability", data).children)
                } catch (_: AsnFailure) {
                    // Leave as bytes.
                }
            }
            if (node.name == "cn-CommonGSM-MAP-NAS-SysInfo") bytes(value)?.let { return NasGsm.commonSystemInformation(node.name, it) }
            // 2G classmarks in the 3G capability: classmark 2 with IEI and length (GSM-Classmark2), 3 as value only.
            if (node.name == "gsm-Classmark2") bytes(value)?.takeIf { it.size > 2 }?.let { return NasCapabilities.classmark2(node.name, it.copyOfRange(2, it.size)) }
            if (node.name == "gsm-Classmark3") bytes(value)?.let { return NasCapabilities.classmark3(node.name, it) }
            return node
        }
        // Whole blocks only: a segment (with an index or segment count) is skipped.
        val segment = node.children.any { it.name == "segmentIndex" || it.name == "seg-Count" }
        val type = if (segment) null else node.children.firstOrNull { it.name == "sib-Type" }?.value?.let(::sibType)
        // CN-domain NAS system information is decoded per the domain given beside it.
        val domain = node.children.firstOrNull { it.name == "cn-DomainIdentity" }?.value
        return AsnNode(node.name, node.value, node.children.map { child ->
            // 3G capability in INTER RAT HANDOVER INFO: an octet string whose type 25.331 gives only in a comment.
            if (node.name == "ue-CapabilityContainer" && child.name == "present" && child.value != null) {
                bytes(child.value)?.let { data ->
                    try {
                        return@map AsnNode(child.name, null, umts.decode("UE-RadioAccessCapabilityInfo", data).children.map { expandUmts(it, uplink) })
                    } catch (_: AsnFailure) {
                        // Leave as bytes.
                    }
                }
            }
            if (domain == "cs-domain" || domain == "ps-domain") {
                fun info(leaf: AsnNode) = leaf.value?.let(::bytes)?.let { NasGsm.domainSystemInformation(leaf.name, it, circuit = domain == "cs-domain") } ?: leaf
                when {
                    child.name == "cn-DomainSpecificNAS-Info" && child.value != null -> return@map info(child)
                    child.name == "cn-Type" -> return@map AsnNode(child.name, child.value, child.children.map { if (it.name == "gsm-MAP" && it.value != null) info(it) else it })
                }
            }
            if (type != null && (child.name == "sib-Data-variable" || child.name == "sib-Data-fixed") && child.value != null) {
                bitBytes(child.value)?.let { data ->
                    try {
                        AsnNode(child.name, null, umts.decode(type, data).children.map { expandUmts(it, uplink) })
                    } catch (_: AsnFailure) {
                        null
                    }
                } ?: child
            } else {
                expandUmts(child, uplink)
            }
        })
    }

    /** SIB-Type names ("systemInformationBlockType3", "schedulingBlock1") mapped to schema types. */
    internal fun sibType(value: String): String? = when {
        value == "masterInformationBlock" -> "MasterInformationBlock"
        value.startsWith("systemInformationBlockType") -> "SysInfoType" + value.removePrefix("systemInformationBlockType")
        value.startsWith("schedulingBlock") -> "SysInfoTypeSB" + value.removePrefix("schedulingBlock")
        else -> null
    }

    /** Bytes of a bit string in decoder notation ("'0101'B", "0a1b… (226 bits)"), the last byte zero-padded. */
    private fun bitBytes(value: String): ByteArray? {
        if (value.startsWith("'") && value.endsWith("'B")) {
            val body = value.substring(1, value.length - 2)
            if (body.isEmpty() || body.any { it != '0' && it != '1' }) return null
            return ByteArray((body.length + 7) / 8) { index ->
                body.substring(index * 8, minOf(body.length, index * 8 + 8)).padEnd(8, '0').toInt(2).toByte()
            }
        }
        return bytes(value.substringBefore(' '))
    }

    /** An unnamed NR configuration PDU: the first usual type the bytes decode as exactly. */
    private fun nrPiece(bytes: ByteArray): AsnNode? =
        listOf("RadioBearerConfig", "CellGroupConfig", "RRCReconfiguration").firstNotNullOfOrNull { nr.decodeExactly(it, bytes) }

    /**
     * Fields of a fix (a place, a speed, a time, sensor readings) that are LPP types (TS 37.355). RRC declares them as
     * plain octets and names the type only in the field's description: 36.331 LocationInfo, 38.331 CommonLocationInfo.
     */
    private val LPP_TYPES: Map<String, String> = buildMap {
        fun lppType(type: String, vararg fields: String) = fields.forEach { this[it] = type }
        lppType(
            "Ellipsoid-Point", "ellipsoid-Point-r10", "coarseLocationInfo-r17",
            // ReferenceLocation, the same coding (satellite cells and areas).
            "referenceLocation-r17", "referenceLocation-r18", "referenceLocation1-r17", "referenceLocation2-r17", "referenceLocation1-r18",
            "referenceLocation2-r18", "movingReferenceLocation-r18", "fixedReferenceLocation-r18", "tn-ReferenceLocation-r18",
            "circularAreaReferenceLocation-r19", "atg-gNB-Location-r18", "refLoc-r19", "refLocList-r19", "center-r19",
        )
        lppType("EllipsoidPointWithAltitude", "ellipsoidPointWithAltitude-r10")
        lppType("Ellipsoid-PointWithUncertaintyCircle", "ellipsoidPointWithUncertaintyCircle-r11")
        lppType("EllipsoidPointWithUncertaintyEllipse", "ellipsoidPointWithUncertaintyEllipse-r11")
        lppType("EllipsoidPointWithAltitudeAndUncertaintyEllipsoid", "ellipsoidPointWithAltitudeAndUncertaintyEllipsoid-r11")
        lppType("EllipsoidArc", "ellipsoidArc-r11")
        lppType("Polygon", "polygon-r11", "polygonArea-r19")
        lppType("HorizontalVelocity", "horizontalVelocity-r10")
        lppType("HorizontalWithVerticalVelocity", "verticalVelocity-r15")
        lppType("HorizontalWithVerticalVelocityAndUncertainty", "verticalVelocityAndUncertainty-r15")
        lppType("LocationCoordinates", "locationCoordinate-r16", "wayPointLocation-r18")
        lppType("Velocity", "velocityEstimate-r16")
        lppType("LocationError", "locationError-r16")
        lppType("LocationSource-r13", "locationSource-r16")
        lppType("DisplacementTimeStamp-r15", "locationTimestamp-r16")
        lppType("Sensor-MeasurementInformation-r13", "sensor-MeasurementInformation-r16", "uncomBarPreMeasResult-r17")
        lppType("Sensor-MotionInformation-r15", "sensor-MotionInformation-r16")
    }

    /**
     * An RRC octet string of an LPP type ([LPP_TYPES]), decoded; the time of day of a fix is an integer without a type
     * of its own, INTEGER (0..3599999): 22 bits, then padding. Null for other fields and bytes that don't match.
     */
    private fun fix(name: String, field: String, hex: String): AsnNode? {
        if (field == "gnss-TOD-msec-r10" || field == "gnss-TOD-msec-r16") {
            val data = bytes(hex)?.takeIf { it.size == 3 } ?: return null
            val bits = data.fold(0) { sum, byte -> (sum shl 8) or (byte.toInt() and 0xFF) }
            return (bits ushr 2).takeIf { bits and 3 == 0 && it <= 3_599_999 }?.let { AsnNode(name, it.toString(), emptyList()) }
        }
        val type = LPP_TYPES[field] ?: return null
        return bytes(hex)?.let { lpp.decodeExactly(type, it) }?.let { AsnNode(name, it.value, it.children) }
    }

    /** The tree with octet strings that contain messages decoded in place. */
    private fun expand(node: AsnNode, nrSide: Boolean): AsnNode {
        if (node.children.isEmpty()) {
            node.value?.let { fix(node.name, node.name, it) }?.let { return it }
            val inner = node.value?.let { inside(node.name, it, nrSide) } ?: return node
            return AsnNode(node.name, null, inner.children.map { expand(it, inner.nrSide) })
        }
        // A capability container's type is given by the sibling field.
        val rat = node.children.firstOrNull { it.name == "rat-Type" }?.value
        // So is the target-RAT message in a handover out of NR.
        val target = if (nrSide && node.name == "mobilityFromNRCommand") node.children.firstOrNull { it.name == "targetRAT-Type" }?.value else null
        return AsnNode(node.name, node.value, node.children.map { child ->
            if (target == "eutra" && child.name == "targetRAT-MessageContainer" && child.value != null) {
                handoverToLte(child.value)?.let { AsnNode(child.name, null, it.children.map { part -> expand(part, it.nrSide) }) } ?: child
            } else if (rat != null && (child.name == "ueCapabilityRAT-Container" || child.name == "ue-CapabilityRAT-Container") && child.value != null) {
                capability(rat, child.value)?.let { AsnNode(child.name, null, it.children.map { part -> expand(part, it.nrSide) }) } ?: child
            } else if (rat != null && child.name == "capabilityRequestFilter" && child.value != null) {
                // An NR capability enquiry's per-RAT filter; the sibling field gives the RAT.
                requestFilter(rat, child.value)?.let { AsnNode(child.name, null, it.children.map { part -> expand(part, it.nrSide) }) } ?: child
            } else if (child.children.isEmpty() && child.name.startsWith("[") && child.value != null) {
                // A list element is typed by its list: a NAS message of dedicatedInfoNASList, a place of refLocList-r19.
                fix(child.name, node.name, child.value) ?: inside(node.name, child.value, nrSide)?.let { AsnNode(child.name, null, it.children.map { part -> expand(part, it.nrSide) }) } ?: child
            } else {
                expand(child, nrSide)
            }
        })
    }

    private class Inner(val children: List<AsnNode>, val nrSide: Boolean)

    /**
     * Nested content of field [name] with bytes [hex], by name. Called for every leaf, so the name is checked first.
     */
    private fun inside(name: String, hex: String, nrSide: Boolean): Inner? {
        val open: (ByteArray) -> Inner? = when {
            // NR carried by LTE: the SCG configuration and its bearers.
            !nrSide && name.startsWith("nr-SecondaryCellGroupConfig") -> { bytes -> Inner(nr.decode("RRCReconfiguration", bytes).children, true) }
            !nrSide && name.startsWith("nr-RadioBearerConfig") -> { bytes -> Inner(nr.decode("RadioBearerConfig", bytes).children, true) }
            nrSide && (name == "secondaryCellGroup" || name == "masterCellGroup") -> { bytes -> Inner(nr.decode("CellGroupConfig", bytes).children, true) }
            !nrSide && name.startsWith("dedicatedInfoNAS") -> { bytes -> Nas.lte(bytes)?.let { Inner(expandNas(it).children, false) } }
            nrSide && name.startsWith("dedicatedNAS-Message") -> { bytes -> Nas.nr(bytes)?.let { Inner(expandNas(it).children, true) } }
            // One RAT's message carried over the other's connection ("ul-DCCH-MessageNR-r15",
            // "dl-DCCH-MessageEUTRA-r16"): NR measurement reports and responses over LTE (EN-DC) and vice versa, and
            // NR-DC SCG messages over the MCG (ULInformationTransferMRDC's ul-DCCH-MessageNR). The third character is
            // checked first, as every leaf comes here.
            name.length > 16 && name[2] == '-' && name.startsWith("DCCH-Message", 3) -> {
                val type = if (name[0] == 'u') "UL-DCCH-Message" else "DL-DCCH-Message"
                when {
                    name.startsWith("NR", 15) -> { bytes -> Inner(nr.decode(type, bytes).children, true) }
                    name.startsWith("EUTRA", 15) -> { bytes -> Inner(lte.decode(type, bytes).children, false) }
                    else -> return null
                }
            }
            !nrSide && name.length > 19 && name[3] == '-' && name.startsWith("scg-ConfigResponseNR") -> { bytes -> Inner(nr.decode("RRCReconfigurationComplete", bytes).children, true) }
            // Capability enquiry extensions, each an octet string of its own type.
            nrSide && name == "ue-CapabilityEnquiryExt" -> { bytes -> Inner(nr.decode("UECapabilityEnquiry-v1560-IEs", bytes).children, true) }
            !nrSide && name.startsWith("requestedFreqBandsNR-MRDC") -> { bytes -> Inner(nr.decode("FreqBandList", bytes).children, true) }
            !nrSide && name.startsWith("requestedCapabilityNR") -> { bytes -> Inner(nr.decode("UE-CapabilityRequestFilterNR", bytes).children, true) }
            !nrSide && name.startsWith("requestedCapabilityCommon") -> { bytes -> Inner(nr.decode("UE-CapabilityRequestFilterCommon", bytes).children, true) }
            // The NR filter an LTE capability was built for, and an SCG failure's NR measurements: NR types in LTE
            // octet strings, which 36.331 cannot express with CONTAINING.
            !nrSide && name.startsWith("appliedCapabilityFilterCommon") -> { bytes -> Inner(nr.decode("UE-CapabilityRequestFilterCommon", bytes).children, true) }
            !nrSide && name.startsWith("measResultSCG-r1") -> { bytes -> Inner(nr.decode("MeasResultSCG-Failure", bytes).children, true) }
            // UTRA system information container in LTE RRCConnectionRelease / redirection (TS 36.331).
            !nrSide && name.startsWith("utra-BCCH-Container") -> { bytes -> Inner(expandUmts(umts.decode("System-Information-Container", bytes), uplink = false).children, false) }
            // Sidelink / PC5 relay & preconfiguration containers inside NR and LTE Uu/PC5 RRC messages.
            // (sl-PagingDelivery-r17, sl-SIB1-Delivery-r17, sl-SystemInformationDelivery-r17 use CONTAINING in the schema.)
            nrSide && name.startsWith("sl-MeasResultServingRelay") -> { bytes -> Inner(nr.decode("SL-MeasResultRelay-r17", bytes).children, true) }
            nrSide && name.startsWith("sl-MeasResultsCandRelay") -> { bytes -> Inner(nr.decode("SL-MeasResultListRelay-r17", bytes).children, true) }
            nrSide && name.startsWith("sl-PreconfigurationNR") -> { bytes -> Inner(nr.decode("SL-PreconfigurationNR-r16", bytes).children, true) }
            !nrSide && name.startsWith("sl-Preconfiguration-r12") -> { bytes -> Inner(lte.decode("SL-Preconfiguration-r12", bytes).children, false) }
            !nrSide && name.startsWith("sl-V2X-Preconfiguration") -> { bytes -> Inner(lte.decode("SL-V2X-Preconfiguration-r14", bytes).children, false) }
            else -> return null
        }
        val bytes = bytes(hex) ?: return null
        return try {
            open(bytes)
        } catch (_: AsnFailure) {
            null
        }
    }

    /** LTE reconfiguration in an NR-to-LTE handover (TS 38.331 MobilityFromNRCommand): a whole DL-DCCH message. */
    private fun handoverToLte(hex: String): Inner? {
        val bytes = bytes(hex) ?: return null
        return try {
            Inner(lte.decode("DL-DCCH-Message", bytes).children, false)
        } catch (_: AsnFailure) {
            null
        }
    }

    /** An NR enquiry's per-RAT filter: NR's own for nr and eutra-nr, a whole LTE enquiry for eutra (TS 38.331). */
    private fun requestFilter(rat: String, hex: String): Inner? {
        val bytes = bytes(hex) ?: return null
        return try {
            when (rat) {
                "nr", "eutra-nr" -> Inner(nr.decode("UE-CapabilityRequestFilterNR", bytes).children, true)
                "eutra" -> Inner(lte.decode("UECapabilityEnquiry", bytes).children, false)
                else -> null
            }
        } catch (_: AsnFailure) {
            null
        }
    }

    private fun capability(rat: String, hex: String): Inner? {
        val bytes = bytes(hex) ?: return null
        return try {
            when (rat) {
                // 36.331 / 38.331: classmark 2 as a full element (IEI 0x33, length, value), then classmark 3's value.
                "geran-cs" -> if (bytes.size >= 5 && bytes[0].toInt() == 0x33 && bytes[1].toInt() == 3) {
                    Inner(listOf(NasCapabilities.classmark2("mobileStationClassmark2", bytes.copyOfRange(2, 5)), NasCapabilities.classmark3("mobileStationClassmark3", bytes.copyOfRange(5, bytes.size))), false)
                } else {
                    null
                }
                // 3G capability: 25.331 INTER RAT HANDOVER INFO, decoded like other 3G messages.
                "utra" -> Inner(expandUmts(umts.decode("InterRATHandoverInfo", bytes), uplink = true).children, false)
                // MS radio access capability value (36.331 / 38.331).
                "geran-ps" -> Inner(listOf(NasCapabilities.msRadioAccessCapability("msRadioAccessCapability", bytes)), false)
                "eutra" -> Inner(lte.decode("UE-EUTRA-Capability", bytes).children, false)
                "nr" -> Inner(nr.decode("UE-NR-Capability", bytes).children, true)
                "eutra-nr" -> Inner(nr.decode("UE-MRDC-Capability", bytes).children, true)
                else -> null
            }
        } catch (_: AsnFailure) {
            null
        }
    }

    /** Parses [AsnSchema.hex] output back to bytes; null for anything else. */
    private fun bytes(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (index in out.indices) {
            val high = nibble(hex[index * 2])
            val low = nibble(hex[index * 2 + 1])
            if (high < 0 || low < 0) return null
            out[index] = (high shl 4 or low).toByte()
        }
        return out
    }

    private fun nibble(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        else -> -1
    }
}
