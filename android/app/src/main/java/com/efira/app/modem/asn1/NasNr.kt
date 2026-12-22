package com.efira.app.modem.asn1

import com.efira.app.modem.Pco

/**
 * 5G NAS (TS 24.501) decoder: the header (security type, message type) and all 5GMM/5GSM messages and their IEs:
 * registration, service and control-plane service, authentication and security mode, de-registration, configuration
 * update, notification, transports (nested session messages, SMS, SOR, UPU, UE policies/URSP, multiple payloads) and
 * PDU sessions (establishment, authentication, modification, release, status, QoS rules and flows, mapped EPS bearers,
 * extended PCOs).
 *
 * Optional IEs follow TS 24.007 §11.2.4 as used by 24.501: IEI 0x80 and up is a half octet (type 1), 0x70–0x7F has a
 * two-octet length (TLV-E), the few fixed-length ones (TV) are marked in each message's own table, all others have a
 * one-octet length (TLV). An IEI means different IEs in different messages (0x34: emergency numbers in a registration
 * accept, additional request result in a service accept), so every message has its own table.
 *
 * Nested messages go only as deep as the specification lets them: a payload container of type 1 holds a 5GSM message,
 * multiple payloads hold no multiple payloads, a protected message holds a plain one, and the message in a NAS message
 * container holds no NAS message container.
 */
internal object NasNr {
    /** [contained]: [message] is the content of a NAS message container (see [container]). */
    fun decode(message: ByteArray, trace: NasTrace? = null, contained: Boolean = false): AsnNode? {
        if (message.size < 3) return null
        val parts = ArrayList<AsnNode>()
        when (u8(message, 0)) {
            SM -> {
                if (message.size < 4) return null
                parts += leaf("extendedProtocolDiscriminator", "5GS session management")
                parts += leaf("pduSessionIdentity", u8(message, 1).toString())
                parts += leaf("procedureTransactionIdentity", u8(message, 2).toString())
                val type = u8(message, 3)
                parts += leaf("messageType", "0x%02x".format(type))
                body(parts, message, 4, trace, contained) { sm(type, it) }
                return AsnNode("5GSM", null, parts)
            }
            MM -> {
                parts += leaf("extendedProtocolDiscriminator", "5GS mobility management")
                val security = u8(message, 1) and 0x0F
                parts += leaf("securityHeaderType", SECURITY.getOrElse(security) { security.toString() })
                if (security == 0) {
                    val type = u8(message, 2)
                    parts += leaf("messageType", "0x%02x".format(type))
                    body(parts, message, 3, trace, contained) { mm(type, it) }
                } else {
                    if (message.size < 7) return null
                    parts += leaf("messageAuthenticationCode", AsnSchema.hex(message.copyOfRange(2, 6)))
                    parts += leaf("sequenceNumber", u8(message, 6).toString())
                    trace?.element("messageAuthenticationCode", 2, 4)
                    trace?.end(7)
                    // Integrity only: the inner message is readable, if it is plain (§9.9). A 5GSM one is opened as
                    // well, since the record is named after it (qc/L3).
                    val plain = message.size > 8 && (u8(message, 7) == SM || u8(message, 7) == MM && u8(message, 8) and 0x0F == 0)
                    val inner = if ((security == 1 || security == 3) && plain) decode(message.copyOfRange(7, message.size), trace?.shifted(7)) else null
                    if (inner == null) trace?.done()
                    if (inner != null) parts += AsnNode("message", null, inner.children) else rest(parts, message, 7, "ciphered")
                }
                return AsnNode("5GMM", null, parts)
            }
            else -> return null
        }
    }

    /**
     * A message's fields from [from]; anything not described stays bytes. On a parse failure the fields before the IE
     * that doesn't fit are kept, followed by the bytes from that IE on.
     */
    private fun body(parts: MutableList<AsnNode>, message: ByteArray, from: Int, trace: NasTrace?, contained: Boolean, read: (Reader) -> Unit) {
        trace?.end(from)
        val reader = Reader(message, from, trace, contained)
        try {
            read(reader)
        } catch (_: IndexOutOfBoundsException) {
            parts += reader.out
            rest(parts, message, reader.read)
            return
        }
        parts += reader.out
        trace?.done()
        rest(parts, message, reader.at)
    }

    private class Reader(val b: ByteArray, var at: Int, val trace: NasTrace?, val contained: Boolean) {
        val out = ArrayList<AsnNode>()

        /** Start of the last octets read (a field's value). */
        private var valueAt = at
        private var valueSize = 0

        /** End of the last successfully read field. */
        var read = at
        fun u8(): Int = (b[at++].toInt() and 0xFF).also { value(1) }
        fun take(count: Int): ByteArray {
            if (count < 0 || at + count > b.size) throw IndexOutOfBoundsException()
            return b.copyOfRange(at, at + count).also {
                at += count
                value(count)
            }
        }
        private fun value(size: Int) {
            valueAt = at - size
            valueSize = size
        }
        fun lv(): ByteArray = take(u8())
        fun lve(): ByteArray = take((u8() shl 8) or u8())
        fun add(node: AsnNode) {
            out += node
            read = at
            trace?.element(node.name, valueAt, valueSize)
            trace?.end(at)
        }

        /** A field in the low nibble of the last octet read; the high nibble is its IEI. */
        fun half(node: AsnNode) {
            out += node
            read = at
            trace?.half(node.name, valueAt, upper = false)
            trace?.end(at)
        }
    }

    // ── 5GMM ──────────────────────────────────────────────────────────

    private fun mm(type: Int, r: Reader) {
        when (type) {
            0x41 -> {
                val octet = r.u8()
                r.add(leaf("registrationType", REGISTRATION_TYPES.getOrElse(octet and 7) { (octet and 7).toString() } + if (octet and 8 != 0) ", follow-on request pending" else ""))
                r.add(leaf("ngKsi", keySet(octet shr 4)))
                r.add(identity("mobileIdentity", r.lve()))
                optional(r, REGISTRATION_REQUEST, REGISTRATION_REQUEST_HALVES)
            }
            0x42 -> {
                r.add(leaf("registrationResult", registrationResult(r.lv())))
                optional(r, REGISTRATION_ACCEPT, REGISTRATION_ACCEPT_HALVES)
            }
            0x43 -> optional(r, REGISTRATION_COMPLETE)
            // Rejects, authentication failure (UE side) and status: the 5GMM cause comes first.
            0x44, 0x4D, 0x59, 0x5F, 0x64 -> {
                r.add(leaf("mmCause", mmCause(r.u8())))
                optional(r, when (type) { 0x44 -> REGISTRATION_REJECT; 0x4D -> SERVICE_REJECT; 0x59 -> AUTHENTICATION_FAILURE; else -> emptyMap() })
            }
            0x45 -> {
                val octet = r.u8()
                r.add(leaf("deregistrationType", deregistration(octet and 0x0F)))
                r.add(leaf("ngKsi", keySet(octet shr 4)))
                r.add(identity("mobileIdentity", r.lve()))
                optional(r, mapOf(0x71 to nasMessageContainer))
            }
            0x46, 0x48, 0x55 -> optional(r, emptyMap())
            0x47 -> {
                r.add(leaf("deregistrationType", deregistration(r.u8() and 0x0F)))
                optional(r, DEREGISTRATION_NET)
            }
            0x4C -> {
                val octet = r.u8()
                r.add(leaf("ngKsi", keySet(octet and 0x0F)))
                r.add(leaf("serviceType", SERVICE_TYPES.getOrElse(octet shr 4) { "${octet shr 4}" }))
                r.add(identity("sTmsi", r.lve()))
                optional(r, SERVICE_REQUEST)
            }
            0x4E -> optional(r, SERVICE_ACCEPT)
            0x4F -> {
                val octet = r.u8()
                r.add(leaf("controlPlaneServiceType", controlPlaneServiceType(octet and 0x0F)))
                r.add(leaf("ngKsi", keySet(octet shr 4)))
                optional(r, CONTROL_PLANE_SERVICE_REQUEST, CONTROL_PLANE_SERVICE_HALVES)
            }
            // Network slice-specific authentication (§8.2.31–8.2.33): the slice, and EAP.
            0x50, 0x51, 0x52 -> {
                r.add(leaf("sNssai", slice(r.lv())))
                r.add(eapMessage("eapMessage", r.lve()))
                optional(r, emptyMap())
            }
            0x54 -> optional(r, CONFIGURATION_UPDATE, CONFIGURATION_UPDATE_HALVES)
            // Authentication (§8.2.1–8.2.5): ngKSI and ABBA, then the challenge (RAND, AUTN) or EAP; the phone's RES*.
            0x56 -> {
                r.half(leaf("ngKsi", keySet(r.u8() and 0x0F)))
                r.add(leaf("abba", AsnSchema.hex(r.lv())))
                optional(r, AUTHENTICATION_REQUEST)
            }
            0x57 -> optional(r, AUTHENTICATION_RESPONSE)
            0x58 -> optional(r, AUTHENTICATION_REJECT)
            0x5A -> {
                r.half(leaf("ngKsi", keySet(r.u8() and 0x0F)))
                r.add(eapMessage("eapMessage", r.lve()))
                optional(r, AUTHENTICATION_RESULT)
            }
            0x5B -> {
                r.add(leaf("identityType", IDENTITY_TYPES.getOrElse(r.u8() and 7) { "?" }))
                optional(r, emptyMap())
            }
            0x5C -> {
                r.add(identity("mobileIdentity", r.lve()))
                optional(r, emptyMap())
            }
            0x5D -> {
                val algorithms = r.u8()
                r.add(AsnNode("selectedNasSecurityAlgorithms", null, listOf(leaf("ciphering", "5G-EA${algorithms shr 4}"), leaf("integrity", "5G-IA${algorithms and 0x0F}"))))
                r.add(leaf("ngKsi", keySet(r.u8() and 0x0F)))
                r.add(NasCapabilities.ueSecurityCapability("replayedUeSecurityCapabilities", r.lv()))
                optional(r, SECURITY_OPTIONS, SECURITY_HALVES)
            }
            // IMEISV if requested, and the initial registration or service request, now complete and unciphered.
            0x5E -> optional(r, SECURITY_MODE_COMPLETE)
            0x65 -> {
                r.half(leaf("accessType", accessType(r.u8() and 0x03)))
                optional(r, emptyMap())
            }
            0x66 -> optional(r, mapOf(0x50 to pduSessionStatus))
            0x67, 0x68 -> {
                val kind = r.u8() and 0x0F
                r.add(leaf("payloadContainerType", payloadType(kind)))
                r.add(payload(kind, r.lve()))
                if (type == 0x67) optional(r, UL_NAS_TRANSPORT, UL_NAS_TRANSPORT_HALVES) else optional(r, DL_NAS_TRANSPORT)
            }
            // Message types not described here stay bytes: guessed IEs would name (and the anonymous copy keep) bytes of
            // another meaning.
            else -> Unit
        }
    }

    // ── 5GSM ──────────────────────────────────────────────────────────

    /** Each message has its own table: an IEI means different IEs in different 5GSM messages (0x70, 0x73, 0x29, 0x7A). */
    private fun sm(type: Int, r: Reader) {
        when (type) {
            0xC1 -> {
                r.add(integrityRate("integrityProtectionMaximumDataRate", r.take(2)))
                optional(r, ESTABLISHMENT_REQUEST, ESTABLISHMENT_REQUEST_HALVES)
            }
            0xC2 -> {
                val octet = r.u8()
                r.add(leaf("selectedPduSessionType", sessionType(octet and 7)))
                r.add(leaf("selectedSscMode", "SSC mode ${(octet shr 4) and 7}"))
                r.add(qosRules("authorizedQosRules", r.lve()))
                r.add(ambr("sessionAmbr", r.lv()))
                optional(r, ESTABLISHMENT_ACCEPT, ESTABLISHMENT_ACCEPT_HALVES)
            }
            0xC5, 0xC6 -> {
                r.add(eapMessage("eapMessage", r.lve()))
                optional(r, if (type == 0xC5) DOWN_PCO_ONLY else UP_PCO_ONLY)
            }
            0xC7 -> optional(r, SESSION_AUTHENTICATION_RESULT)
            0xC9 -> optional(r, MODIFICATION_REQUEST, MODIFICATION_REQUEST_HALVES)
            0xCB -> optional(r, MODIFICATION_COMMAND, MODIFICATION_COMMAND_HALVES)
            0xCC -> optional(r, MODIFICATION_COMPLETE)
            0xD1, 0xD4 -> optional(r, RELEASE_REQUEST)
            0xC3, 0xCA, 0xCD, 0xD2, 0xD3, 0xD6 -> {
                r.add(leaf("smCause", smCause(r.u8())))
                when (type) {
                    0xC3 -> optional(r, ESTABLISHMENT_REJECT, ESTABLISHMENT_REJECT_HALVES)
                    0xCA -> optional(r, MODIFICATION_REJECT)
                    0xCD -> optional(r, UP_PCO_ONLY)
                    0xD2 -> optional(r, DOWN_PCO_ONLY)
                    0xD3 -> optional(r, RELEASE_COMMAND, RELEASE_COMMAND_HALVES)
                    else -> optional(r, emptyMap())
                }
            }
            // Service-level authentication command and complete (§8.3.17, 8.3.18).
            0xD8, 0xD9 -> {
                r.add(leaf("serviceLevelAaContainer", AsnSchema.hex(r.lve())))
                optional(r, emptyMap())
            }
            0xDA -> optional(r, REMOTE_UE_REPORT)
            0xDB -> optional(r, emptyMap())
            // Message types not described here stay bytes: guessed IEs would name (and the anonymous copy keep) bytes of
            // another meaning.
            else -> Unit
        }
    }

    // ── Optional IEs ──────────────────────────────────────────────────

    private open class Element(val name: String, val show: (String, ByteArray) -> AsnNode = { name, b -> leaf(name, AsnSchema.hex(b)) })

    /** A type 3 (TV) IE: [octets] of value after the IEI, no length. */
    private class Fixed(name: String, val octets: Int, show: (String, ByteArray) -> AsnNode = { name, b -> leaf(name, AsnSchema.hex(b)) }) : Element(name, show)

    private fun optional(r: Reader, known: Map<Int, Element>, halves: Map<Int, String> = emptyMap()) {
        // A registration request's payload is decoded by the type given in the preceding half octet.
        var payloadKind: Int? = null
        while (r.at < r.b.size) {
            val iei = r.u8()
            if (iei >= 0x80) {
                // Half octet: the high nibble is the IEI, the low one the value.
                val element = halves[iei shr 4]
                if (element == "payloadContainerType") payloadKind = iei and 0x0F
                r.half(leaf(element ?: "element 0x%X".format(iei shr 4), HALF_VALUES[element]?.invoke(iei and 0x0F) ?: (iei and 0x0F).toString()))
                continue
            }
            val element = known[iei]
            val value = when {
                element is Fixed -> r.take(element.octets)
                iei in 0x70..0x7F -> r.lve()
                else -> r.lv()
            }
            r.add(
                when {
                    element == null -> leaf("element 0x%02x".format(iei), AsnSchema.hex(value))
                    // The contained message is the whole initial message, which carries no NAS message container.
                    element === nasMessageContainer && r.contained -> leaf(element.name, AsnSchema.hex(value))
                    element.name == "payloadContainer" && payloadKind != null -> payload(payloadKind, value)
                    else -> element.show(element.name, value)
                },
            )
        }
    }

    /**
     * Payload container (§9.11.3.39), decoded in place: a 5GSM message, SMS, SOR, UE policy (URSP), UPU, or multiple
     * payloads. [entry]: an entry of multiple payloads, which holds no multiple payloads (§5.4.5.2.3, §5.4.5.3.3 handle
     * an entry by the single-payload cases).
     */
    private fun payload(kind: Int, b: ByteArray, entry: Boolean = false): AsnNode {
        val inner = when (kind) {
            1 -> if (isSessionMessage(b)) decode(b)?.children else null
            2 -> NasGsm.sms("payloadContainer", b)?.children
            4 -> sorTransparentContainer("payloadContainer", b).children.takeIf { it.isNotEmpty() }
            5 -> UePolicy.decode(b)
            6 -> upuTransparentContainer("payloadContainer", b).children.takeIf { it.isNotEmpty() }
            15 -> if (entry) null else multiplePayloads(b)
            else -> null
        }
        return if (inner != null) AsnNode("payloadContainer", null, inner) else leaf("payloadContainer", AsnSchema.hex(b))
    }

    /** N1 SM information (payload container type 1) is a 5GSM message (Table 9.11.3.39.1). */
    internal fun isSessionMessage(b: ByteArray): Boolean = b.isNotEmpty() && u8(b, 0) == SM

    /** A NAS message container that is read: the plain registration, de-registration or service request (§4.4.6). */
    internal fun opensContainer(b: ByteArray): Boolean = b.size >= 3 && u8(b, 0) == MM && u8(b, 1) and 0x0F == 0 && u8(b, 2) in CONTAINED

    private fun payloadType(kind: Int): String = PAYLOAD_TYPES.getOrElse(kind) { kind.toString() }

    /**
     * Names for half-octet IE values (others are shown as numbers): request types (§9.11.3.47), NSSAI inclusion
     * modes (§9.11.3.37A), allowed SSC modes (§9.11.4.5) and access types (§9.11.2.1A).
     */
    private val HALF_VALUES: Map<String, (Int) -> String> = mapOf(
        "requestType" to { value ->
            listOf("", "initial request", "existing PDU session", "initial emergency request", "existing emergency PDU session", "modification request", "MA PDU request")
                .getOrNull(value)?.takeIf { it.isNotEmpty() }?.let { "$value ($it)" } ?: value.toString()
        },
        "nssaiInclusionMode" to { value -> "ABCD"[value and 3].toString() },
        "payloadContainerType" to ::payloadType,
        "allowedSscMode" to { value ->
            listOfNotNull("SSC 1".takeIf { value and 1 != 0 }, "SSC 2".takeIf { value and 2 != 0 }, "SSC 3".takeIf { value and 4 != 0 })
                .joinToString(", ").ifEmpty { value.toString() }
        },
        "accessType" to { value -> accessType(value and 3) },
    )

    /** Security mode command IEs (§8.2.25); the EPS algorithms for a move to LTE are two octets without a length. */
    private val SECURITY_HALVES = mapOf(0xE to "imeisvRequest")
    private val SECURITY_OPTIONS = mapOf(
        0x57 to Fixed("selectedEpsNasSecurityAlgorithms", 1) { name, b ->
            AsnNode(name, null, listOf(leaf("ciphering", "EEA${(u8(b, 0) shr 4) and 7}"), leaf("integrity", "EIA${u8(b, 0) and 7}")))
        },
        0x36 to Element("additional5gSecurityInformation", NasCapabilities::additionalSecurityInformation),
        // More than 5 octets: the network replayed the phone's whole S1 UE network capability.
        0x19 to Element("replayedS1UeSecurityCapabilities") { name, b -> if (b.size > 5) NasCapabilities.ueNetworkCapability(name, b) else NasCapabilities.securityCapability(name, b) },
        0x78 to Element("eapMessage", ::eapMessage), 0x38 to Element("abba"),
    )

    // IEs shared by several messages.
    private val guti = Element("guti") { name, b -> identity(name, b) }
    private val mmCauseElement = Fixed("mmCause", 1) { name, b -> leaf(name, mmCause(u8(b, 0))) }
    private val pduSessionStatus = Element("pduSessionStatus", ::sessions)
    private val uplinkDataStatus = Element("uplinkDataStatus", ::sessions)
    private val allowedPduSessionStatus = Element("allowedPduSessionStatus", ::sessions)
    private val reactivationResult = Element("pduSessionReactivationResult") { name, b ->
        leaf(name, sessionIds(b).let { if (it.isEmpty()) "none failed" else "failed: ${it.joinToString(", ")}" })
    }
    private val reactivationErrorCause = Element("pduSessionReactivationResultErrorCause", ::reactivationErrors)
    private val nasMessageContainer = Element("nasMessageContainer", ::container)
    private val taiList = Element("taiList") { name, b -> NasLte.taiList(name, b, tac = 3) }
    private val allowedNssai = Element("allowedNssai", ::nssai)
    private val configuredNssai = Element("configuredNssai", ::nssai)
    private val rejectedNssai = Element("rejectedNssai", ::rejectedNssai)
    private val extendedRejectedNssai = Element("extendedRejectedNssai", ::extendedRejectedNssai)
    private val eapElement = Element("eapMessage", ::eapMessage)
    private val sorElement = Element("sorTransparentContainer", ::sorTransparentContainer)
    private val ladnInfoElement = Element("ladnInformation", ::ladnInformation)
    private val serviceAreaElement = Element("serviceAreaList", ::serviceAreaList)
    private val cagInfoElement = Element("cagInformationList", ::cagInformationList)
    private val extendedCagInfoElement = Element("extendedCagInformationList")
    private val nssrgInfoElement = Element("nssrgInformation", ::nssrgInformation)
    private val accessCategoriesElement = Element("operatorDefinedAccessCategoryDefinitions", ::accessCategories)
    private val truncatedSTmsiElement = Element("truncated5gSTmsiConfiguration", ::truncatedSTmsi)
    private val epsBearerContextStatus = Element("epsBearerContextStatus", NasLte::bearers)
    private val pduSessionId = Fixed("pduSessionIdentity", 1) { name, b -> leaf(name, u8(b, 0).toString()) }
    private val t3346 = Element("t3346Value", ::timer2)
    private val t3448 = Element("t3448Value", ::timer2)
    private val t3502 = Element("t3502Value", ::timer2)
    private val backOffTimerValue = Element("backOffTimerValue", ::timer3)
    private val lowerBoundTimerValue = Element("lowerBoundTimerValue", ::timer3)
    private val ueRequestTypeElement = Element("ueRequestType", ::ueRequestType)
    private val pagingRestrictionElement = Element("pagingRestriction", ::pagingRestriction)

    /** Registration complete (§8.2.8). */
    private val REGISTRATION_COMPLETE = mapOf(0x73 to sorElement)

    /**
     * Network-initiated deregistration request (§8.2.14), after the type. 0x1D and 0x1E (forbidden TAIs, which are
     * locations) are not described, so they stay bytes and the anonymous copy zeroes them.
     */
    private val DEREGISTRATION_NET = mapOf(
        0x58 to mmCauseElement, 0x5F to t3346, 0x6D to rejectedNssai, 0x75 to cagInfoElement, 0x68 to extendedRejectedNssai,
        0x71 to extendedCagInfoElement, 0x3A to lowerBoundTimerValue,
    )

    /** Control plane service request (§8.2.30). */
    private val CONTROL_PLANE_SERVICE_REQUEST = mapOf(
        0x6F to Element("ciotSmallDataContainer", ::ciotSmallData),
        0x7B to Element("payloadContainer"), 0x12 to pduSessionId,
        0x50 to pduSessionStatus, 0x40 to uplinkDataStatus, 0x71 to nasMessageContainer,
        0x24 to Element("additionalInformation"), 0x25 to allowedPduSessionStatus,
        0x29 to ueRequestTypeElement, 0x28 to pagingRestrictionElement,
    )
    private val CONTROL_PLANE_SERVICE_HALVES = mapOf(0x8 to "payloadContainerType", 0xF to "releaseAssistanceIndication")

    /** Registration request (§8.2.6). */
    private val REGISTRATION_REQUEST = mapOf(
        0x10 to Element("mmCapability", NasCapabilities::mmCapability), 0x2E to Element("ueSecurityCapability", NasCapabilities::ueSecurityCapability),
        0x2F to Element("requestedNssai", ::nssai), 0x52 to Fixed("lastVisitedRegisteredTai", 6, ::tai),
        0x17 to Element("s1UeNetworkCapability", NasCapabilities::ueNetworkCapability), 0x40 to uplinkDataStatus, 0x50 to pduSessionStatus,
        0x2B to Element("ueStatus", NasCapabilities::ueStatus), 0x77 to Element("additionalGuti") { name, b -> identity(name, b) }, 0x25 to allowedPduSessionStatus,
        0x18 to Element("ueUsageSetting") { name, b -> leaf(name, if (u8(b, 0) and 0x01 != 0) "data centric" else "voice centric") },
        0x51 to Element("requestedDrxParameters", ::drx),
        // Registration from LTE: the attach or TAU request that would have been sent there (integrity protected only).
        0x70 to Element("epsNasMessageContainer") { name, b -> NasLte.decode(b, uplink = true)?.let { AsnNode(name, null, it.children) } ?: leaf(name, AsnSchema.hex(b)) },
        0x74 to Element("ladnIndication", ::ladnIndication), 0x7B to Element("payloadContainer"), 0x53 to Element("updateType", NasCapabilities::updateType),
        0x41 to Element("mobileStationClassmark2", NasCapabilities::classmark2), 0x42 to Element("supportedCodecs", NasCapabilities::supportedCodecs), 0x71 to nasMessageContainer, 0x60 to epsBearerContextStatus,
        0x6E to Element("requestedExtendedDrxParameters", ::extendedDrx),
        0x6A to Element("t3324Value", ::timer3), 0x67 to Element("ueRadioCapabilityId"), 0x35 to Element("requestedMappedNssai", ::nssai),
        0x48 to Element("additionalInformationRequested", ::additionalInfoRequested),
        0x29 to ueRequestTypeElement, 0x28 to pagingRestrictionElement,
        0x3B to Element("requestedT3512Value", ::timer3),
    )
    private val REGISTRATION_REQUEST_HALVES = mapOf(0xC to "nonCurrentNativeNasKeySetIdentifier", 0xB to "micoIndication", 0x8 to "payloadContainerType", 0x9 to "networkSlicingIndication", 0xA to "n5gcIndication")

    /** Registration accept (§8.2.7). */
    private val REGISTRATION_ACCEPT = mapOf(
        0x77 to guti, 0x4A to Element("equivalentPlmns") { name, b -> NasLte.plmnList(name, b) }, 0x54 to taiList, 0x15 to allowedNssai,
        0x11 to rejectedNssai, 0x31 to configuredNssai, 0x21 to Element("networkFeatureSupport", NasCapabilities::networkFeatureSupport), 0x50 to pduSessionStatus,
        0x26 to reactivationResult, 0x72 to reactivationErrorCause, 0x79 to ladnInfoElement,
        0x27 to serviceAreaElement, 0x5E to Element("t3512Value", ::timer3), 0x5D to Element("nonThreeGppDeregistrationTimer", ::timer2),
        0x16 to t3502, 0x34 to Element("emergencyNumberList", NasLte::emergencyNumbers), 0x7A to Element("extendedEmergencyNumberList"),
        0x73 to sorElement, 0x78 to eapElement, 0x76 to accessCategoriesElement,
        0x51 to Element("negotiatedDrxParameters", ::drx), 0x60 to epsBearerContextStatus, 0x6E to Element("negotiatedExtendedDrxParameters", ::extendedDrx),
        0x6C to Element("t3447Value", ::timer3), 0x6B to t3448, 0x6A to Element("t3324Value", ::timer3),
        0x67 to Element("ueRadioCapabilityId"), 0x39 to Element("pendingNssai", ::nssai), 0x74 to Element("cipheringKeyData"),
        0x75 to cagInfoElement, 0x1B to truncatedSTmsiElement, 0x68 to extendedRejectedNssai,
        0x35 to Element("additionalRequestResult", ::additionalRequestResult),
        0x70 to nssrgInfoElement, 0x71 to extendedCagInfoElement,
    )
    private val REGISTRATION_ACCEPT_HALVES = mapOf(0xB to "micoIndication", 0x9 to "networkSlicingIndication", 0xA to "nssaiInclusionMode", 0xD to "non3gppNwProvidedPolicies", 0xE to "radioCapabilityIdDeletion")

    /** Registration reject (§8.2.9), after the cause; 0x1D and 0x1E (forbidden TAIs) are not described, as above. */
    private val REGISTRATION_REJECT = mapOf(
        0x5F to t3346, 0x16 to t3502, 0x78 to eapElement, 0x69 to rejectedNssai, 0x75 to cagInfoElement, 0x68 to extendedRejectedNssai,
        0x71 to extendedCagInfoElement, 0x3A to lowerBoundTimerValue, 0x62 to Element("extended5gmmCause", ::extendedMmCause),
    )

    /** Service request (§8.2.16): non-cleartext IEs go ciphered in the NAS message container. */
    private val SERVICE_REQUEST = mapOf(
        0x40 to uplinkDataStatus, 0x50 to pduSessionStatus, 0x25 to allowedPduSessionStatus, 0x71 to nasMessageContainer,
        0x29 to ueRequestTypeElement, 0x28 to pagingRestrictionElement,
    )

    /** Service accept (§8.2.17): which sessions are active and which failed to reactivate. */
    private val SERVICE_ACCEPT = mapOf(
        0x50 to pduSessionStatus, 0x26 to reactivationResult, 0x72 to reactivationErrorCause, 0x78 to eapElement, 0x6B to t3448,
        0x34 to Element("additionalRequestResult", ::additionalRequestResult),
    )

    /** Service reject (§8.2.18), after the cause; 0x1D and 0x1E (forbidden TAIs) are not described, as above. */
    private val SERVICE_REJECT = mapOf(
        0x50 to pduSessionStatus, 0x5F to t3346, 0x78 to eapElement, 0x6B to t3448, 0x75 to cagInfoElement,
        0x71 to extendedCagInfoElement, 0x3A to lowerBoundTimerValue,
    )

    /** Configuration update command (§8.2.19). */
    private val CONFIGURATION_UPDATE = mapOf(
        0x77 to guti, 0x54 to taiList, 0x15 to allowedNssai, 0x27 to serviceAreaElement, 0x79 to ladnInfoElement,
        0x43 to Element("fullNameForNetwork", NasLte::networkName), 0x45 to Element("shortNameForNetwork", NasLte::networkName),
        0x46 to Fixed("localTimeZone", 1, NasLte::timeZone), 0x47 to Fixed("universalTimeAndLocalTimeZone", 7, NasLte::timeAndZone),
        0x49 to Element("networkDaylightSavingTime", NasLte::daylightSaving),
        0x31 to configuredNssai, 0x11 to rejectedNssai, 0x76 to accessCategoriesElement,
        0x6C to Element("t3447Value", ::timer3), 0x75 to cagInfoElement, 0x67 to Element("ueRadioCapabilityId"),
        0x44 to Element("registrationResult") { name, b -> leaf(name, registrationResult(b)) }, 0x1B to truncatedSTmsiElement,
        0x68 to extendedRejectedNssai, 0x70 to nssrgInfoElement, 0x71 to extendedCagInfoElement,
    )
    private val CONFIGURATION_UPDATE_HALVES = mapOf(
        0xD to "configurationUpdateIndication", 0xB to "micoIndication", 0x9 to "networkSlicingIndication", 0xF to "smsIndication",
        0xA to "radioCapabilityIdDeletion", 0xC to "additionalConfigurationIndication", 0xE to "priorityIndication",
    )

    /** Authentication request (§8.2.1), after ngKSI and ABBA: the 5G AKA challenge (RAND without a length, AUTN) or EAP. */
    private val AUTHENTICATION_REQUEST = mapOf(
        0x21 to Fixed("authenticationParameterRand", 16), 0x20 to Element("authenticationParameterAutn", NasGsm::autn), 0x78 to eapElement,
    )

    /** Authentication response (§8.2.2): RES* or EAP. */
    private val AUTHENTICATION_RESPONSE = mapOf(0x2D to Element("authenticationResponseParameter"), 0x78 to eapElement)

    /** Authentication result (§8.2.3), after ngKSI and EAP. */
    private val AUTHENTICATION_RESULT = mapOf(0x38 to Element("abba"))

    /** Authentication failure (§8.2.4), after the cause: AUTS on a sequence number mismatch. */
    private val AUTHENTICATION_FAILURE = mapOf(0x30 to Element("authenticationFailureParameter", NasGsm::auts))

    /** Authentication reject (§8.2.5). */
    private val AUTHENTICATION_REJECT = mapOf(0x78 to eapElement)

    /** Security mode complete (§8.2.26). */
    private val SECURITY_MODE_COMPLETE = mapOf(
        0x77 to Element("imeisv") { name, b -> identity(name, b) }, 0x71 to nasMessageContainer,
        0x78 to Element("nonImeisvPei") { name, b -> identity(name, b) },
    )

    /** UL NAS transport (§8.2.10), after the payload. */
    private val UL_NAS_TRANSPORT = mapOf(
        0x12 to pduSessionId,
        0x59 to Fixed("oldPduSessionIdentity", 1) { name, b -> leaf(name, u8(b, 0).toString()) },
        0x22 to Element("sNssai") { name, b -> leaf(name, slice(b)) }, 0x25 to Element("dnn") { name, b -> leaf(name, dnn(b)) },
        0x24 to Element("additionalInformation"),
    )
    private val UL_NAS_TRANSPORT_HALVES = mapOf(0x8 to "requestType", 0xA to "maPduSessionInformation", 0xF to "releaseAssistanceIndication", 0x9 to "payloadContainerInformation")

    /** DL NAS transport (§8.2.11), after the payload. */
    private val DL_NAS_TRANSPORT = mapOf(
        0x12 to pduSessionId, 0x24 to Element("additionalInformation"),
        0x58 to mmCauseElement, 0x37 to backOffTimerValue, 0x3A to lowerBoundTimerValue,
    )

    // ── 5GSM tables ───────────────────────────────────────────────────

    private val smCauseElement = Fixed("smCause", 1) { name, b -> leaf(name, smCause(u8(b, 0))) }
    private val epcoUp = Element("extendedProtocolConfigurationOptions") { name, b -> ConfigurationOptions.decode(name, b, uplink = true) }
    private val epcoDown = Element("extendedProtocolConfigurationOptions") { name, b -> ConfigurationOptions.decode(name, b, uplink = false) }
    private val backOffTimer = Element("backOffTimerValue", ::timer3)
    private val congestionReattempt = Element("congestionReattemptIndicator", ::congestionReattemptIndicator)
    private val reAttempt = Element("reAttemptIndicator", ::reAttemptIndicator)
    private val smCapability = Element("smCapability", NasCapabilities::smCapability)
    private val packetFilters = Fixed("maximumNumberOfSupportedPacketFilters", 2) { name, b ->
        leaf(name, if (b.size == 2) ((u8(b, 0) shl 3) or (u8(b, 1) shr 5)).toString() else AsnSchema.hex(b))
    }
    private val rqTimer = Fixed("rqTimerValue", 1, NasLte::timer)
    private val qosFlows = Element("qosFlowDescriptions", ::flows)
    private val mappedBearerContexts = Element("mappedEpsBearerContexts", ::mappedBearers)
    private val ipHeaderCompression = Element("ipHeaderCompressionConfiguration")
    private val ethernetHeaderCompression = Element("ethernetHeaderCompressionConfiguration")
    private val portManagement = Element("portManagementInformationContainer")
    private val serviceLevelAa = Element("serviceLevelAaContainer")
    private val atsss = Element("atsssContainer")
    private val ursp = Element("urspRuleEnforcementReports")
    private val alternativeSlice = Element("alternativeSNssai") { name, b -> leaf(name, slice(b)) }

    /** PDU session establishment request (§8.3.1). */
    private val ESTABLISHMENT_REQUEST = mapOf(
        0x28 to smCapability, 0x55 to packetFilters, 0x39 to Element("smPduDnRequestContainer", ::dnRequestContainer), 0x7B to epcoUp,
        0x66 to ipHeaderCompression, 0x6E to Element("dsTtEthernetPortMacAddress"), 0x6F to Element("ueDsTtResidenceTime"), 0x74 to portManagement,
        0x1F to ethernetHeaderCompression, 0x29 to Element("suggestedInterfaceIdentifier", ::pduAddress), 0x72 to serviceLevelAa,
        0x70 to Element("requestedMbsContainer"), 0x34 to Element("pduSessionPairId"), 0x35 to Element("rsn"), 0x36 to ursp,
    )
    private val ESTABLISHMENT_REQUEST_HALVES = mapOf(0x9 to "pduSessionType", 0xA to "sscMode", 0xB to "alwaysOnPduSessionRequested")

    /** PDU session establishment accept (§8.3.2), after the session-AMBR. */
    private val ESTABLISHMENT_ACCEPT = mapOf(
        0x59 to smCauseElement, 0x29 to Element("pduAddress", ::pduAddress), 0x56 to rqTimer, 0x22 to Element("sNssai") { name, b -> leaf(name, slice(b)) },
        0x75 to mappedBearerContexts, 0x78 to eapElement, 0x79 to qosFlows, 0x7B to epcoDown, 0x25 to Element("dnn") { name, b -> leaf(name, dnn(b)) },
        0x17 to Element("smNetworkFeatureSupport"), 0x18 to Element("servingPlmnRateControl", NasLte::servingPlmnRateControl), 0x77 to atsss,
        0x66 to ipHeaderCompression, 0x1F to ethernetHeaderCompression, 0x72 to serviceLevelAa, 0x71 to Element("receivedMbsContainer"),
        0x70 to Element("n3qai"), 0x73 to Element("protocolDescription"), 0x38 to Element("ecnMarkingForL4sIndication"),
    )
    private val ESTABLISHMENT_ACCEPT_HALVES = mapOf(0x8 to "alwaysOnPduSessionIndication", 0xC to "controlPlaneOnlyIndication")

    /** PDU session establishment reject (§8.3.3), after the cause. */
    private val ESTABLISHMENT_REJECT = mapOf(
        0x37 to backOffTimer, 0x78 to eapElement, 0x61 to congestionReattempt, 0x7B to epcoDown, 0x1D to reAttempt, 0x72 to serviceLevelAa, 0x77 to atsss,
    )
    private val ESTABLISHMENT_REJECT_HALVES = mapOf(0xF to "allowedSscMode")

    /** Session messages whose only optional IE is the extended PCO (§8.3.4, 8.3.5, 8.3.11, 8.3.13). */
    private val UP_PCO_ONLY = mapOf(0x7B to epcoUp)
    private val DOWN_PCO_ONLY = mapOf(0x7B to epcoDown)

    /** PDU session authentication result (§8.3.6). */
    private val SESSION_AUTHENTICATION_RESULT = mapOf(0x78 to eapElement, 0x7B to epcoDown)

    /** PDU session modification request (§8.3.7); older UEs send the mapped EPS bearer contexts under 0x7F. */
    private val MODIFICATION_REQUEST = mapOf(
        0x28 to smCapability, 0x59 to smCauseElement, 0x55 to packetFilters, 0x13 to Fixed("integrityProtectionMaximumDataRate", 2, ::integrityRate),
        0x7A to Element("requestedQosRules", ::qosRules), 0x79 to qosFlows, 0x75 to mappedBearerContexts, 0x7F to mappedBearerContexts, 0x7B to epcoUp,
        0x74 to portManagement, 0x66 to ipHeaderCompression, 0x1F to ethernetHeaderCompression, 0x70 to Element("requestedMbsContainer"),
        0x72 to serviceLevelAa, 0x73 to Element("nonThreeGppDelayBudget"), 0x36 to ursp, 0x7C to Element("nonThreeGppDeviceInformation"),
    )
    private val MODIFICATION_REQUEST_HALVES = mapOf(0xB to "alwaysOnPduSessionRequested")

    /** PDU session modification reject (§8.3.8), after the cause. */
    private val MODIFICATION_REJECT = mapOf(0x37 to backOffTimer, 0x61 to congestionReattempt, 0x7B to epcoDown, 0x1D to reAttempt)

    /** PDU session modification command (§8.3.9); older networks send the mapped EPS bearer contexts under 0x7F. */
    private val MODIFICATION_COMMAND = mapOf(
        0x59 to smCauseElement, 0x2A to Element("sessionAmbr", ::ambr), 0x56 to rqTimer, 0x7A to Element("authorizedQosRules", ::qosRules),
        0x75 to mappedBearerContexts, 0x7F to mappedBearerContexts, 0x79 to qosFlows, 0x7B to epcoDown, 0x77 to atsss, 0x66 to ipHeaderCompression, 0x74 to portManagement,
        0x1E to Element("servingPlmnRateControl", NasLte::servingPlmnRateControl), 0x1F to ethernetHeaderCompression, 0x71 to Element("receivedMbsContainer"),
        0x72 to serviceLevelAa, 0x5A to alternativeSlice, 0x70 to Element("n3qai"), 0x73 to Element("protocolDescription"),
        0x38 to Element("ecnMarkingForL4sIndication"),
    )
    private val MODIFICATION_COMMAND_HALVES = mapOf(0x8 to "alwaysOnPduSessionIndication")

    /** PDU session modification complete (§8.3.10); the cause comes from older UEs. */
    private val MODIFICATION_COMPLETE = mapOf(0x7B to epcoUp, 0x74 to portManagement, 0x59 to smCauseElement)

    /** PDU session release request and complete (§8.3.12, 8.3.15). */
    private val RELEASE_REQUEST = mapOf(0x59 to smCauseElement, 0x7B to epcoUp)

    /** PDU session release command (§8.3.14), after the cause. */
    private val RELEASE_COMMAND = mapOf(
        0x37 to backOffTimer, 0x78 to eapElement, 0x61 to congestionReattempt, 0x7B to epcoDown, 0x72 to serviceLevelAa, 0x5A to alternativeSlice,
    )
    private val RELEASE_COMMAND_HALVES = mapOf(0xD to "accessType")

    /** Remote UE report (§8.3.19). */
    private val REMOTE_UE_REPORT = mapOf(0x76 to Element("remoteUeContextConnected"), 0x70 to Element("remoteUeContextDisconnected"))

    // ── Values ────────────────────────────────────────────────────────

    /**
     * 5GS mobile identity (§9.11.3.4): SUCI (with protection scheme; MSIN in clear for the null scheme), 5G-GUTI,
     * 5G-S-TMSI, IMEI(SV).
     */
    internal fun identity(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "none")
        val kind = u8(b, 0) and 7
        val parts = ArrayList<AsnNode>()
        parts += leaf("type", IDENTITY_TYPES.getOrElse(kind) { kind.toString() })
        when (kind) {
            1 -> if (b.size >= 8) {
                val format = (u8(b, 0) shr 4) and 7
                parts += leaf("supiFormat", if (format == 0) "IMSI" else if (format == 1) "network specific identifier" else format.toString())
                if (format == 0) {
                    parts += leaf("plmn", NasLte.plmn(b, 1))
                    val scheme = u8(b, 6) and 0x0F
                    parts += leaf("protectionScheme", SCHEMES.getOrElse(scheme) { "scheme $scheme" })
                    parts += leaf("homeNetworkPublicKeyIdentifier", u8(b, 7).toString())
                    val output = b.copyOfRange(8, b.size)
                    parts += leaf("schemeOutput", if (scheme == 0) bcd(output) else AsnSchema.hex(output))
                }
            }
            2 -> if (b.size >= 11) {
                parts += leaf("plmn", NasLte.plmn(b, 1))
                parts += leaf("amfRegionId", u8(b, 4).toString())
                parts += leaf("amfSetId", ((u8(b, 5) shl 2) or (u8(b, 6) shr 6)).toString())
                parts += leaf("amfPointer", (u8(b, 6) and 0x3F).toString())
                parts += leaf("tmsi", AsnSchema.hex(b.copyOfRange(7, 11)))
            }
            4 -> if (b.size >= 7) {
                parts += leaf("amfSetId", ((u8(b, 1) shl 2) or (u8(b, 2) shr 6)).toString())
                parts += leaf("amfPointer", (u8(b, 2) and 0x3F).toString())
                parts += leaf("tmsi", AsnSchema.hex(b.copyOfRange(3, 7)))
            }
            3, 5 -> parts += leaf("digits", ((u8(b, 0) shr 4).takeIf { it < 10 }?.toString() ?: "") + bcd(b.copyOfRange(1, b.size)))
            else -> parts += leaf("bytes", AsnSchema.hex(b))
        }
        return AsnNode(name, null, parts)
    }

    /** NSSAI: consecutive length-prefixed S-NSSAIs. */
    private fun nssai(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val length = u8(b, at)
            if (at + 1 + length > b.size) break
            out += leaf("[${out.size}]", slice(b.copyOfRange(at + 1, at + 1 + length)))
            at += 1 + length
        }
        return AsnNode(name, null, out)
    }

    /** An S-NSSAI as "eMBB" or "eMBB · SD 000001" (standard SSTs by name, TS 23.501 §5.15.2.2). */
    internal fun slice(b: ByteArray): String {
        if (b.isEmpty()) return "?"
        val sst = when (val value = u8(b, 0)) {
            1 -> "eMBB"
            2 -> "URLLC"
            3 -> "MIoT"
            4 -> "V2X"
            5 -> "HMTC"
            6 -> "HDLLC"
            else -> "SST $value"
        }
        return if (b.size >= 4) "$sst · SD ${AsnSchema.hex(b.copyOfRange(1, 4))}" else sst
    }

    /** EAP message (§9.11.2.2, RFC 3748): code, identifier, length, and method type for Request/Response. */
    private fun eapMessage(name: String, b: ByteArray): AsnNode {
        if (b.size < 4) return leaf(name, AsnSchema.hex(b))
        val code = u8(b, 0)
        val parts = arrayListOf(
            leaf("code", EAP_CODES.getOrElse(code) { code.toString() }),
            leaf("identifier", u8(b, 1).toString()),
            leaf("length", ((u8(b, 2) shl 8) or u8(b, 3)).toString()),
        )
        if ((code == 1 || code == 2) && b.size >= 5) {
            val method = u8(b, 4)
            parts += leaf("type", EAP_TYPES[method]?.let { "$method ($it)" } ?: method.toString())
            if (b.size > 5) parts += leaf("data", AsnSchema.hex(b.copyOfRange(5, b.size)))
        } else if (b.size > 4) {
            parts += leaf("data", AsnSchema.hex(b.copyOfRange(4, b.size)))
        }
        return AsnNode(name, null, parts)
    }

    /** Rejected NSSAI (§9.11.3.46): per entry length+cause in one octet, followed by SST and optional SD. */
    private fun rejectedNssai(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val head = u8(b, at)
            val length = head shr 4
            val cause = head and 0x0F
            if (length == 0 || at + 1 + length > b.size) return leaf(name, AsnSchema.hex(b))
            out += AsnNode("[${out.size}]", null, listOf(
                leaf("sNssai", slice(b.copyOfRange(at + 1, at + 1 + length))),
                leaf("cause", REJECTED_NSSAI_CAUSES[cause]?.let { "$cause ($it)" } ?: cause.toString()),
            ))
            at += 1 + length
        }
        return if (out.isEmpty()) leaf(name, "none") else AsnNode(name, null, out)
    }

    /**
     * Extended rejected NSSAI (§9.11.3.75): partial lists with optional back-off timer and rejected S-NSSAIs. Type of
     * list in bits 7–5 (0, or 1 with a back-off timer; others reserved), number of elements in bits 4–1 (8–15 count as
     * 8).
     */
    private fun extendedRejectedNssai(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val head = u8(b, at++)
            val type = (head shr 4) and 7
            if (type > 1) return leaf(name, AsnSchema.hex(b))
            val count = minOf((head and 0x0F) + 1, 8)
            val parts = ArrayList<AsnNode>()
            if (type == 1 && at < b.size) parts += timer3("backOffTimerValue", byteArrayOf(b[at++]))
            repeat(count) {
                if (at >= b.size) return leaf(name, AsnSchema.hex(b))
                val h = u8(b, at++)
                val len = h shr 4
                val cause = h and 0x0F
                if (len == 0 || at + len > b.size) return leaf(name, AsnSchema.hex(b))
                parts += AsnNode("[${parts.size}]", null, listOf(
                    leaf("sNssai", slice(b.copyOfRange(at, at + len))),
                    leaf("cause", EXTENDED_REJECTED_NSSAI_CAUSES[cause]?.let { "$cause ($it)" } ?: cause.toString()),
                ))
                at += len
            }
            out += AsnNode("[${out.size}]", null, parts)
        }
        return if (out.isEmpty()) leaf(name, AsnSchema.hex(b)) else AsnNode(name, null, out)
    }

    /** PDU session reactivation result error cause (§9.11.3.43): pairs of (PDU session ID, 5GMM cause). */
    private fun reactivationErrors(name: String, b: ByteArray): AsnNode {
        if (b.size < 2 || b.size % 2 != 0) return leaf(name, AsnSchema.hex(b))
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at + 1 < b.size) {
            out += AsnNode("[${out.size}]", null, listOf(leaf("pduSessionIdentity", u8(b, at).toString()), leaf("mmCause", mmCause(u8(b, at + 1)))))
            at += 2
        }
        return AsnNode(name, null, out)
    }

    /**
     * LADN indication (§9.11.3.29): list of length-prefixed LADN DNNs. Empty, it asks for LADN information without
     * naming a DNN (§5.5.1.2.2).
     */
    private fun ladnIndication(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "LADN information requested")
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val len = u8(b, at)
            if (at + 1 + len > b.size) return leaf(name, AsnSchema.hex(b))
            out += leaf("[${out.size}]", dnn(b.copyOfRange(at + 1, at + 1 + len)))
            at += 1 + len
        }
        return AsnNode(name, null, out)
    }

    /** LADN information (§9.11.3.30): consecutive pairs of (length-prefixed DNN, length-prefixed 5GS TAI list). */
    private fun ladnInformation(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val dnnLen = u8(b, at)
            if (at + 1 + dnnLen >= b.size) return leaf(name, AsnSchema.hex(b))
            val dnnText = dnn(b.copyOfRange(at + 1, at + 1 + dnnLen))
            at += 1 + dnnLen
            val taiLen = u8(b, at)
            if (at + 1 + taiLen > b.size) return leaf(name, AsnSchema.hex(b))
            val tais = NasLte.taiList("taiList", b.copyOfRange(at + 1, at + 1 + taiLen), tac = 3)
            at += 1 + taiLen
            out += AsnNode("[${out.size}]", null, listOf(leaf("dnn", dnnText), tais))
        }
        return if (out.isEmpty()) leaf(name, AsnSchema.hex(b)) else AsnNode(name, null, out)
    }

    /** Service area list (§9.11.3.49): partial lists of allowed/non-allowed 5GS tracking areas; 16–31 elements count as 16. */
    private fun serviceAreaList(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val head = u8(b, at++)
            val allowed = if (head and 0x80 != 0) "non-allowed" else "allowed"
            val listType = (head shr 5) and 3
            val count = minOf((head and 0x1F) + 1, 16)
            val parts = arrayListOf(leaf("allowedType", allowed))
            when (listType) {
                0 -> {
                    if (at + 3 + count * 3 > b.size) return leaf(name, AsnSchema.hex(b))
                    val plmn = NasLte.plmn(b, at)
                    at += 3
                    repeat(count) {
                        parts += leaf("tai", "$plmn TAC ${(u8(b, at) shl 16) or (u8(b, at + 1) shl 8) or u8(b, at + 2)}")
                        at += 3
                    }
                }
                1 -> {
                    if (at + 6 > b.size) return leaf(name, AsnSchema.hex(b))
                    val plmn = NasLte.plmn(b, at)
                    val first = (u8(b, at + 3) shl 16) or (u8(b, at + 4) shl 8) or u8(b, at + 5)
                    parts += leaf("taiRange", "$plmn TAC $first..${first + count - 1}")
                    at += 6
                }
                2 -> {
                    if (at + count * 6 > b.size) return leaf(name, AsnSchema.hex(b))
                    repeat(count) {
                        parts += tai("tai", b.copyOfRange(at, at + 6))
                        at += 6
                    }
                }
                3 -> {
                    if (at + 3 > b.size) return leaf(name, AsnSchema.hex(b))
                    parts += leaf("plmn", "${NasLte.plmn(b, at)} (all TACs)")
                    at += 3
                }
            }
            out += AsnNode("[${out.size}]", null, parts)
        }
        return if (out.isEmpty()) leaf(name, AsnSchema.hex(b)) else AsnNode(name, null, out)
    }

    /**
     * SOR transparent container (§9.11.3.51): Steering of Roaming list or UE acknowledgement. With additional
     * parameters (AP, octet 4 bit 5) a PLMN list has a length octet, and what follows it (SOR-CMCI, SNPN information)
     * is shown as bytes.
     */
    private fun sorTransparentContainer(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val head = u8(b, 0)
        val dataType = head and 1
        val parts = arrayListOf(leaf("dataType", if (dataType == 0) "steering of roaming list" else "UE acknowledgement"))
        if (dataType == 0) {
            val listInd = (head shr 1) and 1
            val listType = (head shr 2) and 1
            val ack = (head shr 3) and 1
            parts += leaf("listIndication", if (listInd == 0) "not provided" else "provided")
            parts += leaf("listType", if (listType == 0) "secured packet" else "PLMN ID and access technologies list")
            parts += leaf("ackRequired", if (ack != 0) "yes" else "no")
            if (b.size >= 19) {
                parts += leaf("sorMacIausf", AsnSchema.hex(b.copyOfRange(1, 17)))
                parts += leaf("counterSor", ((u8(b, 17) shl 8) or u8(b, 18)).toString())
                if (b.size > 19) {
                    if (listType == 1 && head and 0x10 != 0) {
                        var at = 19
                        if (listInd == 1) {
                            val end = 20 + u8(b, 19)
                            if (end <= b.size) {
                                plmnList(b, 20, end)?.let { parts += it }
                                at = end
                            }
                        }
                        if (at < b.size) parts += leaf("additionalParameters", AsnSchema.hex(b.copyOfRange(at, b.size)))
                    } else if (listInd == 1 && listType == 1) {
                        plmnList(b, 19, b.size)?.let { parts += it }
                    } else {
                        parts += leaf("securedPacket", AsnSchema.hex(b.copyOfRange(19, b.size)))
                    }
                }
            }
        } else if (b.size >= 17) {
            parts += leaf("sorMacIue", AsnSchema.hex(b.copyOfRange(1, 17)))
        }
        return AsnNode(name, null, parts)
    }

    /** PLMN ID and access technology entries of five octets in [from, end). */
    private fun plmnList(b: ByteArray, from: Int, end: Int): AsnNode? {
        val entries = ArrayList<AsnNode>()
        var at = from
        while (at + 5 <= end) {
            val act = (u8(b, at + 3) shl 8) or u8(b, at + 4)
            entries += leaf("[${entries.size}]", "${NasLte.plmn(b, at)} (${accessTechs(act)})")
            at += 5
        }
        return if (entries.isNotEmpty()) AsnNode("plmnList", null, entries) else null
    }

    /** UE parameters update transparent container (§9.11.3.53A): UPU list or UE acknowledgement. */
    private fun upuTransparentContainer(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val head = u8(b, 0)
        val dataType = head and 1
        val parts = arrayListOf(leaf("dataType", if (dataType == 0) "UE parameters update list" else "UE acknowledgement"))
        if (dataType == 0) {
            parts += leaf("ackRequired", if (head and 2 != 0) "yes" else "no")
            parts += leaf("regRequested", if (head and 4 != 0) "yes" else "no")
            if (b.size >= 19) {
                parts += leaf("upuMacIausf", AsnSchema.hex(b.copyOfRange(1, 17)))
                parts += leaf("counterUpu", ((u8(b, 17) shl 8) or u8(b, 18)).toString())
                if (b.size > 19) parts += leaf("upuDataSet", AsnSchema.hex(b.copyOfRange(19, b.size)))
            }
        } else if (b.size >= 17) {
            parts += leaf("upuMacIue", AsnSchema.hex(b.copyOfRange(1, 17)))
        }
        return AsnNode(name, null, parts)
    }

    /**
     * Multiple payloads (§9.11.3.39, type 15): per entry its length, the number of optional IEs and the payload container
     * type, the optional IEs (each IEI, length, value: figure 9.11.3.39.4), then the contents, decoded by that type.
     * Bytes past what the counts describe are shown as such.
     */
    private fun multiplePayloads(b: ByteArray): List<AsnNode>? {
        if (b.isEmpty()) return null
        val out = ArrayList<AsnNode>()
        var at = 1
        for (index in 0 until u8(b, 0)) {
            if (at + 3 > b.size) break
            val end = at + 2 + ((u8(b, at) shl 8) or u8(b, at + 1))
            if (end < at + 3 || end > b.size) break
            val head = u8(b, at + 2)
            val kind = head and 0x0F
            val parts = arrayListOf(leaf("payloadContainerType", payloadType(kind)))
            var p = at + 3
            var overrun = false
            for (option in 0 until (head shr 4)) {
                if (p + 2 > end || p + 2 + u8(b, p + 1) > end) {
                    overrun = true
                    break
                }
                parts += entryOption(u8(b, p), b.copyOfRange(p + 2, p + 2 + u8(b, p + 1)))
                p += 2 + u8(b, p + 1)
            }
            // An optional IE that overruns its entry leaves where the contents start unknown.
            if (p < end) parts += if (overrun) leaf("informationElements", AsnSchema.hex(b.copyOfRange(p, end))) else payload(kind, b.copyOfRange(p, end), entry = true)
            out += AsnNode("[$index]", null, parts)
            at = end
        }
        if (at < b.size) out += leaf("informationElements", AsnSchema.hex(b.copyOfRange(at, b.size)))
        return out.ifEmpty { null }
    }

    /** An optional IE of a payload container entry (Table 9.11.3.39.1); a type 1 IE has its value in bits 1–4. */
    private fun entryOption(iei: Int, v: ByteArray): AsnNode {
        val name = ENTRY_OPTIONS[iei] ?: return leaf("element 0x%02x".format(iei), AsnSchema.hex(v))
        if (v.isEmpty()) return leaf(name, "")
        return when (iei) {
            0x12, 0x59 -> leaf(name, u8(v, 0).toString())
            0x58 -> leaf(name, mmCause(u8(v, 0)))
            0x37 -> timer3(name, v)
            0x22 -> leaf(name, slice(v))
            0x25 -> leaf(name, dnn(v))
            0x80, 0xF0, 0xA0 -> leaf(name, HALF_VALUES[name]?.invoke(u8(v, 0) and 0x0F) ?: (u8(v, 0) and 0x0F).toString())
            else -> leaf(name, AsnSchema.hex(v))
        }
    }

    private val ENTRY_OPTIONS = mapOf(
        0x12 to "pduSessionIdentity", 0x24 to "additionalInformation", 0x58 to "mmCause", 0x37 to "backOffTimerValue", 0x59 to "oldPduSessionIdentity",
        0x80 to "requestType", 0x22 to "sNssai", 0x25 to "dnn", 0xF0 to "releaseAssistanceIndication", 0xA0 to "maPduSessionInformation",
    )

    private fun accessTechs(bits: Int): String = listOfNotNull(
        "NR".takeIf { bits and 0x0800 != 0 },
        "E-UTRA".takeIf { bits and 0x4000 != 0 },
        "UTRA".takeIf { bits and 0x8000 != 0 },
        "GSM".takeIf { bits and 0x0080 != 0 },
    ).joinToString("/").ifEmpty { "0x%04x".format(bits) }

    /** Operator-defined access category definitions (§9.11.3.38). */
    private fun accessCategories(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val len = u8(b, at++)
            val end = at + len
            if (len < 3 || end > b.size) return leaf(name, AsnSchema.hex(b))
            val prec = u8(b, at++)
            val catHead = u8(b, at++)
            val psac = (catHead and 0x80) != 0
            val catNum = catHead and 0x1F
            val critLen = u8(b, at++)
            if (at + critLen > end) return leaf(name, AsnSchema.hex(b))
            val parts = arrayListOf(leaf("precedence", prec.toString()), leaf("accessCategoryNumber", catNum.toString()))
            if (critLen > 0) parts += leaf("criteria", AsnSchema.hex(b.copyOfRange(at, at + critLen)))
            at += critLen
            if (psac && at < end) parts += leaf("standardizedAccessCategory", (u8(b, at++) and 0x1F).toString())
            out += AsnNode("[${out.size}]", null, parts)
            at = end
        }
        return if (out.isEmpty()) leaf(name, "none") else AsnNode(name, null, out)
    }

    /** CAG information list (§9.11.3.18A): per PLMN allowed CAG IDs and CAG-only indicator. */
    private fun cagInformationList(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val len = u8(b, at++)
            val end = at + len
            if (len < 4 || end > b.size) return leaf(name, AsnSchema.hex(b))
            val plmn = NasLte.plmn(b, at)
            val cagOnly = (u8(b, at + 3) and 1) != 0
            val ids = ArrayList<String>()
            var p = at + 4
            while (p + 4 <= end) {
                ids += "%08x".format((u8(b, p) shl 24) or (u8(b, p + 1) shl 16) or (u8(b, p + 2) shl 8) or u8(b, p + 3))
                p += 4
            }
            out += AsnNode("[${out.size}]", null, listOf(
                leaf("plmn", plmn),
                leaf("cagOnly", if (cagOnly) "yes" else "no"),
                leaf("cagIds", ids.joinToString(", ").ifEmpty { "none" }),
            ))
            at = end
        }
        return if (out.isEmpty()) leaf(name, "none") else AsnNode(name, null, out)
    }

    /** NSSRG information (§9.11.3.82): S-NSSAI to NSSRG values mapping. */
    private fun nssrgInformation(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val len = u8(b, at++)
            val end = at + len
            if (len < 2 || end > b.size) return leaf(name, AsnSchema.hex(b))
            val sliceLen = u8(b, at++)
            if (at + sliceLen > end) return leaf(name, AsnSchema.hex(b))
            val snssai = slice(b.copyOfRange(at, at + sliceLen))
            at += sliceLen
            val groups = (at until end).map { u8(b, it).toString() }
            out += AsnNode("[${out.size}]", null, listOf(leaf("sNssai", snssai), leaf("nssrgs", groups.joinToString(", "))))
            at = end
        }
        return if (out.isEmpty()) leaf(name, AsnSchema.hex(b)) else AsnNode(name, null, out)
    }

    /** Truncated 5G-S-TMSI configuration (§9.11.3.70). */
    private fun truncatedSTmsi(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val o = u8(b, 0)
        return AsnNode(name, null, listOf(leaf("amfSetIdBits", (o shr 4).toString()), leaf("amfPointerBits", (o and 0x0F).toString())))
    }

    /**
     * Extended DRX parameters (§9.11.3.26A, TS 24.008 §10.5.5.32). The eDRX value and the paging time window have one
     * table for NR and another for E-UTRA connected to 5GCN (WB-N1), and the message does not say which access it
     * came over, so both are shown. On NR the paging time window is octet 4's (ePTW); octet 3's applies to E-UTRA.
     */
    private fun extendedDrx(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val o = u8(b, 0)
        val ptw = "E-UTRA " + seconds(((o shr 4) + 1) * 128)
        val edrx = o and 0x0F
        val window = if (b.size < 2) ptw else "NR ${u8(b, 1).let { if (it <= 31) seconds((it + 1) * 128) else it.toString() }}, $ptw"
        val cycle = "NR ${NR_EDRX.getOrElse(edrx) { edrx.toString() }}, E-UTRA ${EUTRA_EDRX[edrx]}"
        return AsnNode(name, null, listOf(leaf("pagingTimeWindow", window), leaf("eDrxCycle", cycle)))
    }

    /** [centis] hundredths of a second as "2.56 s". */
    private fun seconds(centis: Int): String = "%.2f s".format(java.util.Locale.US, centis / 100.0)

    /**
     * Paging restriction (§9.11.3.77). For types 3 and 4 the bitmap lists the PDU sessions whose paging is not
     * restricted.
     */
    private fun pagingRestriction(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val kind = u8(b, 0) and 0x0F
        val parts = arrayListOf(leaf("restrictionType", PAGING_RESTRICTIONS[kind]?.let { "$kind ($it)" } ?: kind.toString()))
        if ((kind == 3 || kind == 4) && b.size >= 3) parts += sessions("unrestrictedPduSessions", b.copyOfRange(1, 3))
        return AsnNode(name, null, parts)
    }

    /** 5GMM UE request type (§9.11.3.76, coded as TS 24.301 §9.9.3.65). */
    private fun ueRequestType(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val v = u8(b, 0) and 0x0F
        return leaf(name, UE_REQUEST_TYPES[v]?.let { "$v ($it)" } ?: v.toString())
    }

    /** Additional information requested (§9.11.3.12A). */
    private fun additionalInfoRequested(name: String, b: ByteArray): AsnNode =
        leaf(name, if (b.isNotEmpty() && u8(b, 0) and 1 != 0) "ciphering key data requested" else "none")

    /** 5GS additional request result (§9.11.3.81): the paging restriction decision (PRD). */
    private fun additionalRequestResult(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val v = u8(b, 0) and 3
        return leaf(name, when (v) {
            0 -> "0 (no additional information)"
            1 -> "1 (paging restriction is accepted)"
            2 -> "2 (paging restriction is rejected)"
            else -> v.toString()
        })
    }

    /** Re-attempt indicator (§9.11.4.17). */
    private fun reAttemptIndicator(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val o = u8(b, 0)
        return AsnNode(name, null, listOf(
            leaf("ratc", if (o and 1 != 0) "not allowed in S1 mode" else "allowed in S1 mode"),
            leaf("eplmnc", if (o and 2 != 0) "not allowed in equivalent PLMNs" else "allowed in equivalent PLMNs"),
        ))
    }

    /** 5GSM congestion re-attempt indicator (§9.11.4.21): where the back-off timer applies. */
    private fun congestionReattemptIndicator(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val o = u8(b, 0)
        return AsnNode(name, null, listOf(
            leaf("abo", if (o and 1 != 0) "all PLMNs" else "registered PLMN"),
            leaf("catbo", if (o and 2 != 0) "current access type" else "3GPP and non-3GPP access"),
        ))
    }

    /**
     * SM PDU DN request container (§9.11.4.15): the UE's identity at the data network, an NAI in UTF-8. Bytes that are
     * not printable text are shown as hex.
     */
    private fun dnRequestContainer(name: String, b: ByteArray): AsnNode {
        val text = String(b, Charsets.UTF_8)
        val printable = '\uFFFD' !in text && text.none { it.isISOControl() }
        return AsnNode(name, null, listOf(leaf("dnSpecificIdentity", if (printable) text else AsnSchema.hex(b))))
    }

    /** Extended 5GMM cause. */
    private fun extendedMmCause(name: String, b: ByteArray): AsnNode =
        leaf(name, if (b.isEmpty()) "" else "0x%02x".format(u8(b, 0)))

    /**
     * CIoT small data container (§9.11.3.18B): data type in bits 8–6; for user data the DDX (bits 5–4) and the PDU
     * session (bits 3–1), for SMS nothing else, for location services the DDX and an additional information of its
     * own length before the data.
     */
    private fun ciotSmallData(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "")
        val head = u8(b, 0)
        val type = head shr 5
        val parts = arrayListOf(leaf("dataType", when (type) { 0 -> "control plane user data"; 1 -> "SMS"; 2 -> "location services"; else -> type.toString() }))
        if (type == 0 || type == 2) parts += leaf("ddx", ((head shr 3) and 3).toString())
        if (type == 0) parts += leaf("pduSessionIdentity", (head and 7).toString())
        var data = 1
        if (type == 2 && b.size > 1 && 2 + u8(b, 1) <= b.size) {
            if (u8(b, 1) > 0) parts += leaf("additionalInformation", AsnSchema.hex(b.copyOfRange(2, 2 + u8(b, 1))))
            data = 2 + u8(b, 1)
        }
        if (b.size > data) parts += leaf("data", AsnSchema.hex(b.copyOfRange(data, b.size)))
        return AsnNode(name, null, parts)
    }

    /** Control plane service type (§9.11.3.18D): bits 3–1; bit 4 is spare. */
    private fun controlPlaneServiceType(half: Int): String = when (val value = half and 7) {
        0 -> "0 (mobile originating request)"
        1 -> "1 (mobile terminating request)"
        2 -> "2 (emergency services)"
        3 -> "3 (emergency services fallback)"
        else -> value.toString()
    }

    private fun accessType(code: Int): String = when (code) {
        1 -> "1 (3GPP access)"
        2 -> "2 (non-3GPP access)"
        else -> code.toString()
    }

    /** 5GS DRX parameters (§9.11.3.2A): requested or assigned paging cycle, in radio frames. */
    private fun drx(name: String, b: ByteArray): AsnNode {
        val value = if (b.isNotEmpty()) u8(b, 0) and 0x0F else return leaf(name, "")
        return leaf(name, when (value) {
            0 -> "not specified"
            in 1..4 -> "${16 shl value} radio frames"
            else -> value.toString()
        })
    }

    private fun pduAddress(name: String, b: ByteArray): AsnNode {
        if (b.isEmpty()) return leaf(name, "none")
        val kind = u8(b, 0) and 7
        val value = b.copyOfRange(1, b.size)
        val parts = arrayListOf(leaf("type", sessionType(kind)))
        when (kind) {
            1 -> if (value.size >= 4) parts += leaf("ipv4", value.take(4).joinToString(".") { (it.toInt() and 0xFF).toString() })
            2 -> if (value.size >= 8) parts += leaf("ipv6InterfaceIdentifier", AsnSchema.hex(value.copyOfRange(0, 8)))
            3 -> if (value.size >= 12) {
                parts += leaf("ipv6InterfaceIdentifier", AsnSchema.hex(value.copyOfRange(0, 8)))
                parts += leaf("ipv4", value.copyOfRange(8, 12).joinToString(".") { (it.toInt() and 0xFF).toString() })
            }
        }
        return AsnNode(name, null, parts)
    }

    /**
     * Integrity protection maximum data rate (§9.11.4.7): the user-plane rate per direction up to which the phone can
     * verify integrity: 64 kbit/s, none, or full rate.
     */
    private fun integrityRate(name: String, b: ByteArray): AsnNode {
        if (b.size < 2) return leaf(name, AsnSchema.hex(b))
        fun way(octet: Int) = when (octet) {
            0x01 -> "NULL"
            0xFF -> "full data rate"
            else -> "64 kbps"
        }
        return AsnNode(name, null, listOf(leaf("uplink", way(u8(b, 0))), leaf("downlink", way(u8(b, 1)))))
    }

    /** Session-AMBR (§9.11.4.14): unit and value per direction, as Kbps / Mbps / Tbps. */
    internal fun ambr(name: String, b: ByteArray): AsnNode {
        if (b.size < 6) return leaf(name, AsnSchema.hex(b))
        return AsnNode(name, null, listOf(leaf("downlink", rate(u8(b, 0), (u8(b, 1) shl 8) or u8(b, 2))), leaf("uplink", rate(u8(b, 3), (u8(b, 4) shl 8) or u8(b, 5)))))
    }

    /**
     * A rate in §9.11.4.14 units (1, 4, 16, 64, 256 Kbps, then the same in Mbps, Gbps…), formatted as for LTE
     * ("2200 Mbps" for 34375 × 64 Kbps).
     */
    private fun rate(unit: Int, value: Int): String {
        if (unit == 0) return "$value (unit not used)"
        // Units above 256 Pbps (25) count as 256 Pbps.
        val known = minOf(unit, 25)
        var kbps = value.toDouble() * (1L shl (2 * ((known - 1) % 5)))
        repeat((known - 1) / 5) { kbps *= 1000 }
        return NasLte.rate(kbps)
    }

    /**
     * QoS flow descriptions (§9.11.4.12): per flow the QFI, operation code and parameters (5QI, GBR/MBR of a GBR flow,
     * averaging window, mapped EPS bearer).
     */
    internal fun flows(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at + 3 <= b.size) {
            val qfi = u8(b, at) and 0x3F
            val operation = u8(b, at + 1) shr 5
            val count = u8(b, at + 2) and 0x3F
            at += 3
            val params = arrayListOf(leaf("qfi", qfi.toString()), leaf("operation", FLOW_OPERATIONS.getOrElse(operation) { operation.toString() }))
            repeat(count) {
                if (at + 2 > b.size) return@repeat
                val id = u8(b, at)
                val length = u8(b, at + 1)
                if (at + 2 + length > b.size) return@repeat
                params += flowParameter(id, b.copyOfRange(at + 2, at + 2 + length))
                at += 2 + length
            }
            out += AsnNode("[${out.size}]", null, params)
        }
        return AsnNode(name, null, out)
    }

    private fun flowParameter(id: Int, v: ByteArray): AsnNode = when {
        id == 1 && v.isNotEmpty() -> leaf("fiveQi", u8(v, 0).toString())
        id in 2..5 && v.size == 3 -> leaf(FLOW_RATES[id - 2], rate(u8(v, 0), (u8(v, 1) shl 8) or u8(v, 2)))
        id == 6 && v.size == 2 -> leaf("averagingWindow", "${(u8(v, 0) shl 8) or u8(v, 1)} ms")
        id == 7 && v.size == 1 -> leaf("epsBearerIdentity", (u8(v, 0) shr 4).toString())
        else -> leaf("parameter 0x%02x".format(id), AsnSchema.hex(v))
    }

    private val FLOW_OPERATIONS = listOf("0", "create new QoS flow description", "delete existing QoS flow description", "modify existing QoS flow description")
    private val FLOW_RATES = listOf("gfbrUplink", "gfbrDownlink", "mfbrUplink", "mfbrDownlink")

    /**
     * QoS rules (§9.11.4.13): packet-to-flow mapping. Each rule: operation code, default-rule flag, packet filters
     * (direction and match: addresses, ports, protocol…), precedence and QFI. Unparseable rules leave the IE as bytes.
     */
    internal fun qosRules(name: String, b: ByteArray): AsnNode {
        val rules = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            if (at + 3 > b.size) return leaf(name, AsnSchema.hex(b))
            val length = (u8(b, at + 1) shl 8) or u8(b, at + 2)
            val end = at + 3 + length
            if (length == 0 || end > b.size) return leaf(name, AsnSchema.hex(b))
            rules += qosRule("[${rules.size}]", u8(b, at), b.copyOfRange(at + 3, end)) ?: return leaf(name, AsnSchema.hex(b))
            at = end
        }
        return AsnNode(name, null, rules)
    }

    private fun qosRule(name: String, id: Int, r: ByteArray): AsnNode? {
        val head = u8(r, 0)
        val operation = head shr 5
        val parts = arrayListOf(leaf("identifier", id.toString()), leaf("operation", RULE_OPERATIONS.getOrElse(operation) { operation.toString() }))
        if (head and 0x10 != 0) parts += leaf("defaultQosRule", "yes")
        val filters = ArrayList<AsnNode>()
        var at = 1
        repeat(head and 0x0F) {
            // "Delete packet filters" lists only IDs; other operations give full filters.
            if (operation == 5) {
                if (at >= r.size) return null
                filters += leaf("[${filters.size}]", "identifier ${u8(r, at) and 0x0F}")
                at++
            } else {
                if (at + 2 > r.size) return null
                val octet = u8(r, at)
                val length = u8(r, at + 1)
                if (at + 2 + length > r.size) return null
                val filter = arrayListOf(leaf("direction", FILTER_DIRECTIONS[(octet shr 4) and 3]), leaf("identifier", (octet and 0x0F).toString()))
                filter += components(r.copyOfRange(at + 2, at + 2 + length))
                filters += AsnNode("[${filters.size}]", null, filter)
                at += 2 + length
            }
        }
        if (filters.isNotEmpty()) parts += AsnNode("packetFilters", null, filters)
        // A deleted rule ends here; others continue with precedence and QFI.
        if (at < r.size) parts += leaf("precedence", u8(r, at++).toString())
        if (at < r.size) {
            val octet = u8(r, at++)
            parts += leaf("qfi", (octet and 0x3F).toString())
            if (octet and 0x40 != 0) parts += leaf("segregation", "requested")
        }
        if (at < r.size) parts += leaf("more", AsnSchema.hex(r.copyOfRange(at, r.size)))
        return AsnNode(name, null, parts)
    }

    /**
     * Packet filter components (§9.11.4.13, Table 9.11.4.13.1; LTE and 2G/3G TFTs, 24.008 §10.5.6.12, are the same plus
     * their own IPv6 remote address/mask), all of which a packet must match. An unknown one ends the list, as bytes.
     */
    internal fun components(b: ByteArray): List<AsnNode> {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            val type = u8(b, at)
            val size = COMPONENT_SIZES[type]
            if (size == null || at + 1 + size > b.size) {
                out += leaf(if (size == null) "component 0x%02x".format(type) else "more", AsnSchema.hex(b.copyOfRange(if (size == null) at + 1 else at, b.size)))
                break
            }
            out += component(type, b.copyOfRange(at + 1, at + 1 + size))
            at += 1 + size
        }
        return out
    }

    private fun component(type: Int, v: ByteArray): AsnNode {
        fun u16(at: Int) = (u8(v, at) shl 8) or u8(v, at + 1)
        fun ipv4(at: Int) = NasLte.ipv4(v, at)
        fun mac(from: Int) = (from until from + 6).joinToString(":") { "%02x".format(u8(v, it)) }
        return when (type) {
            0x01 -> leaf("matchAll", "all traffic")
            0x10 -> leaf("ipv4RemoteAddress", "${ipv4(0)} mask ${ipv4(4)}")
            0x11 -> leaf("ipv4LocalAddress", "${ipv4(0)} mask ${ipv4(4)}")
            0x20 -> leaf("ipv6RemoteAddress", "${Pco.ipv6(v.copyOfRange(0, 16))} mask ${Pco.ipv6(v.copyOfRange(16, 32))}")
            0x21 -> leaf("ipv6RemoteAddress", "${Pco.ipv6(v.copyOfRange(0, 16))}/${u8(v, 16)}")
            0x23 -> leaf("ipv6LocalAddress", "${Pco.ipv6(v.copyOfRange(0, 16))}/${u8(v, 16)}")
            0x30 -> leaf("protocolIdentifier", UePolicy.protocol(u8(v, 0)))
            0x40 -> leaf("localPort", u16(0).toString())
            0x41 -> leaf("localPortRange", "${u16(0)}–${u16(2)}")
            0x50 -> leaf("remotePort", u16(0).toString())
            0x51 -> leaf("remotePortRange", "${u16(0)}–${u16(2)}")
            0x60 -> leaf("securityParameterIndex", AsnSchema.hex(v))
            0x70 -> leaf("typeOfService", "0x%02x mask 0x%02x".format(u8(v, 0), u8(v, 1)))
            0x80 -> leaf("flowLabel", "0x%05x".format(((u8(v, 0) and 0x0F) shl 16) or u16(1)))
            0x81 -> leaf("destinationMacAddress", mac(0))
            0x82 -> leaf("sourceMacAddress", mac(0))
            0x83 -> leaf("cTagVid", (u16(0) and 0x0FFF).toString())
            0x84 -> leaf("sTagVid", (u16(0) and 0x0FFF).toString())
            0x85 -> leaf("cTagPcpDei", "PCP ${(u8(v, 0) shr 1) and 7}, DEI ${u8(v, 0) and 1}")
            0x86 -> leaf("sTagPcpDei", "PCP ${(u8(v, 0) shr 1) and 7}, DEI ${u8(v, 0) and 1}")
            0x87 -> leaf("ethertype", "0x%04x".format(u16(0)))
            0x88 -> leaf("destinationMacAddressRange", "${mac(0)}–${mac(6)}")
            else -> leaf("sourceMacAddressRange", "${mac(0)}–${mac(6)}")
        }
    }

    private val RULE_OPERATIONS = listOf(
        "0", "create new QoS rule", "delete existing QoS rule", "modify existing QoS rule and add packet filters",
        "modify existing QoS rule and replace all packet filters", "modify existing QoS rule and delete packet filters",
        "modify existing QoS rule without modifying packet filters",
    )
    private val FILTER_DIRECTIONS = listOf("0", "downlink only", "uplink only", "bidirectional")

    /** Value length per packet filter component type. */
    private val COMPONENT_SIZES = mapOf(
        0x01 to 0, 0x10 to 8, 0x11 to 8, 0x20 to 32, 0x21 to 17, 0x23 to 17, 0x30 to 1, 0x40 to 2, 0x41 to 4, 0x50 to 2, 0x51 to 4, 0x60 to 4, 0x70 to 2,
        0x80 to 3, 0x81 to 6, 0x82 to 6, 0x83 to 2, 0x84 to 2, 0x85 to 1, 0x86 to 1, 0x87 to 2, 0x88 to 12, 0x89 to 12,
    )

    /**
     * Mapped EPS bearer contexts (§9.11.4.8): the LTE bearers a session maps to on a move to LTE, each with its EBI,
     * operation code, QoS (QCI and bit rates), TFT and APN-AMBR.
     */
    private fun mappedBearers(name: String, b: ByteArray): AsnNode {
        val out = ArrayList<AsnNode>()
        var at = 0
        while (at < b.size) {
            if (at + 4 > b.size) return leaf(name, AsnSchema.hex(b))
            val end = at + 3 + ((u8(b, at + 1) shl 8) or u8(b, at + 2))
            if (end < at + 4 || end > b.size) return leaf(name, AsnSchema.hex(b))
            val head = u8(b, at + 3)
            val parts = arrayListOf(leaf("epsBearerIdentity", (u8(b, at) shr 4).toString()), leaf("operation", BEARER_OPERATIONS.getOrElse(head shr 6) { (head shr 6).toString() }))
            var p = at + 4
            repeat(head and 0x0F) {
                if (p + 2 > end || p + 2 + u8(b, p + 1) > end) return@repeat
                val value = b.copyOfRange(p + 2, p + 2 + u8(b, p + 1))
                parts += when (val id = u8(b, p)) {
                    1 -> NasLte.qos("epsQos", value)
                    2 -> NasLte.extendedQos("extendedEpsQos", value)
                    3 -> NasGsm.trafficFlowTemplate("trafficFlowTemplate", value)
                    4 -> NasLte.ambr("apnAmbr", value)
                    5 -> NasLte.extendedApnAmbr("extendedApnAmbr", value)
                    else -> leaf("parameter 0x%02x".format(id), AsnSchema.hex(value))
                }
                p += 2 + value.size
            }
            if (p < end) parts += leaf("more", AsnSchema.hex(b.copyOfRange(p, end)))
            out += AsnNode("[${out.size}]", null, parts)
            at = end
        }
        return AsnNode(name, null, out)
    }

    private val BEARER_OPERATIONS = listOf("0", "create new EPS bearer", "delete existing EPS bearer", "modify existing EPS bearer")

    /**
     * NAS message container (§9.11.3.33): the phone's complete initial message. In a registration, service or
     * de-registration request it is ciphered (§4.4.6: the outer message carries only cleartext IEs); in a security mode
     * complete it is the plain message, decoded in place. That message is the whole initial message, which carries no
     * NAS message container of its own (§4.4.6).
     */
    private fun container(name: String, b: ByteArray): AsnNode {
        if (opensContainer(b)) decode(b, contained = true)?.let { return AsnNode(name, null, it.children) }
        return AsnNode(name, null, listOf(leaf("ciphered", AsnSchema.hex(b))))
    }

    /** Messages a NAS message container may hold: registration, de-registration and service requests. */
    private val CONTAINED = setOf(0x41, 0x45, 0x4C)

    /** 5GS registration result (§9.11.3.6): access type, SMS over NAS allowed, emergency registration. */
    private fun registrationResult(b: ByteArray): String {
        val octet = if (b.isNotEmpty()) u8(b, 0) else 0
        return listOf("", "3GPP access", "non-3GPP access", "3GPP access and non-3GPP access").getOrElse(octet and 7) { (octet and 7).toString() } +
            (if (octet and 8 != 0) ", SMS over NAS allowed" else "") + (if (octet and 0x20 != 0) ", emergency registered" else "")
    }

    /** PDU session IDs in a bitmap (§9.11.3.44 and similar): bit n of the first two octets; PSI 0 is unused. */
    private fun sessionIds(b: ByteArray): List<Int> = (1 until minOf(b.size, 2) * 8).filter { u8(b, it / 8) and (1 shl (it % 8)) != 0 }

    private fun sessions(name: String, b: ByteArray): AsnNode = leaf(name, sessionIds(b).joinToString(", ").ifEmpty { "none" })

    /** 5GS TAI (§9.11.3.8): PLMN and three-octet TAC. */
    private fun tai(name: String, b: ByteArray): AsnNode =
        if (b.size < 6) leaf(name, AsnSchema.hex(b)) else leaf(name, "${NasLte.plmn(b, 0)} TAC ${(u8(b, 3) shl 16) or (u8(b, 4) shl 8) or u8(b, 5)}")

    /** A DNN (APN-style labels): "internet", "ims". */
    internal fun dnn(b: ByteArray): String {
        val labels = ArrayList<String>()
        var at = 0
        while (at < b.size) {
            val length = u8(b, at)
            if (at + 1 + length > b.size) return String(b, Charsets.US_ASCII)
            labels += String(b, at + 1, length, Charsets.US_ASCII)
            at += 1 + length
        }
        return labels.joinToString(".")
    }

    /** GPRS timer 3 (24.008 §10.5.7.4a): units of 10 min, 1 h, 10 h, 2 s, 30 s, 1 min, 320 h; 7 = deactivated. */
    private fun timer3(name: String, b: ByteArray): AsnNode {
        val octet = if (b.isNotEmpty()) u8(b, 0) else return leaf(name, "?")
        val value = octet and 0x1F
        return leaf(name, when (octet shr 5) {
            0 -> "${value * 10} min"
            1 -> "$value h"
            2 -> "${value * 10} h"
            3 -> "${value * 2} s"
            4 -> "${value * 30} s"
            5 -> "$value min"
            6 -> "${value * 320} h"
            else -> "deactivated"
        })
    }

    /**
     * GPRS timer 2 (24.008 §10.5.7.4, coded as §10.5.7.3): units of 2 s, 1 min, 6 min; 7 = deactivated; other units
     * count in minutes.
     */
    private fun timer2(name: String, b: ByteArray): AsnNode {
        val octet = if (b.isNotEmpty()) u8(b, 0) else return leaf(name, "?")
        val value = octet and 0x1F
        return leaf(name, when (octet shr 5) {
            0 -> "${value * 2} s"
            2 -> "${value * 6} min"
            7 -> "deactivated"
            else -> "$value min"
        })
    }

    private fun deregistration(half: Int): String =
        listOf("", "3GPP access", "non-3GPP access", "3GPP access and non-3GPP access")[half and 3] +
            (if (half and 4 != 0) ", re-registration required" else "") + (if (half and 8 != 0) ", switch off" else "")

    private fun keySet(half: Int): String = if (half and 7 == 7) "no key available" else (half and 7).toString()

    internal fun sessionType(value: Int): String = listOf("?", "IPv4", "IPv6", "IPv4v6", "Unstructured", "Ethernet").getOrElse(value) { value.toString() }

    private fun bcd(b: ByteArray): String = buildString {
        for (octet in b) {
            val low = octet.toInt() and 0x0F
            val high = (octet.toInt() shr 4) and 0x0F
            if (low < 10) append(low)
            if (high < 10) append(high)
        }
    }

    internal fun mmCause(code: Int): String = MM_CAUSES[code]?.let { "$code ($it)" } ?: code.toString()
    internal fun smCause(code: Int): String = SM_CAUSES[code]?.let { "$code ($it)" } ?: code.toString()

    internal val REGISTRATION_TYPES = listOf("0", "1 (initial registration)", "2 (mobility registration updating)", "3 (periodic registration updating)", "4 (emergency registration)", "5 (SNPN onboarding registration)", "6", "7")
    internal val SERVICE_TYPES = listOf(
        "0 (signalling)", "1 (data)", "2 (mobile terminated services)", "3 (emergency services)", "4 (emergency services fallback)",
        "5 (high priority access)", "6 (elevated signalling)",
    )
    private val IDENTITY_TYPES = listOf("no identity", "SUCI", "5G-GUTI", "IMEI", "5G-S-TMSI", "IMEISV", "MAC address", "EUI-64")
    private val SCHEMES = listOf("null scheme", "ECIES profile A", "ECIES profile B")
    private val PAYLOAD_TYPES = listOf(
        "0", "1 (N1 SM information)", "2 (SMS)", "3 (LPP)", "4 (SOR transparent container)", "5 (UE policy container)",
        "6 (UE parameters update transparent container)", "7 (location services)", "8 (CIoT user data container)", "9 (service-level-AA container)",
        "10 (event notification)", "11 (UPP-CMI container)", "12 (SLPP)", "13", "14", "15 (multiple payloads)",
    )
    private val EAP_CODES = listOf("0", "1 (Request)", "2 (Response)", "3 (Success)", "4 (Failure)")
    private val EAP_TYPES = mapOf(1 to "Identity", 2 to "Notification", 3 to "Nak", 4 to "MD5-Challenge", 13 to "EAP-TLS", 18 to "EAP-SIM", 21 to "EAP-TTLS", 23 to "EAP-AKA", 50 to "EAP-AKA'", 254 to "Expanded")
    /** Rejected NSSAI causes (§9.11.3.46). */
    private val REJECTED_NSSAI_CAUSES = mapOf(
        0 to "S-NSSAI not available in current PLMN or SNPN",
        1 to "S-NSSAI not available in current registration area",
        2 to "S-NSSAI failed or revoked for NSSAA",
    )

    /** Extended rejected NSSAI causes (§9.11.3.75). */
    private val EXTENDED_REJECTED_NSSAI_CAUSES = REJECTED_NSSAI_CAUSES + (3 to "S-NSSAI not available due to maximum number of UEs reached")

    /** eDRX cycle by value: E-UTRA connected to 5GCN (the S1, NB-N1 and WB-N1 column) and NR (TS 24.008 §10.5.5.32). */
    private val EUTRA_EDRX = listOf("5.12 s", "10.24 s", "20.48 s", "40.96 s", "61.44 s", "81.92 s", "102.4 s", "122.88 s", "143.36 s", "163.84 s", "327.68 s", "655.36 s", "1310.72 s", "2621.44 s", "5242.88 s", "10485.76 s")
    private val NR_EDRX = listOf("2.56 s", "5.12 s", "10.24 s", "20.48 s", "40.96 s", "81.92 s", "163.84 s", "327.68 s", "655.36 s", "1310.72 s", "2621.44 s", "5242.88 s", "10485.76 s")
    private val PAGING_RESTRICTIONS = mapOf(
        1 to "all paging is restricted", 2 to "all paging is restricted except for voice service",
        3 to "all paging is restricted except for specified PDU sessions", 4 to "all paging is restricted except for voice service and specified PDU sessions",
    )
    private val UE_REQUEST_TYPES = mapOf(1 to "NAS signalling connection release", 2 to "rejection of paging")

    /** Table 9.11.3.2.1. */
    private val MM_CAUSES = mapOf(
        3 to "illegal UE", 5 to "PEI not accepted", 6 to "illegal ME", 7 to "5GS services not allowed", 9 to "UE identity cannot be derived by the network",
        10 to "implicitly de-registered", 11 to "PLMN not allowed", 12 to "tracking area not allowed", 13 to "roaming not allowed in this tracking area",
        15 to "no suitable cells in tracking area", 20 to "MAC failure", 21 to "synch failure", 22 to "congestion", 23 to "UE security capabilities mismatch",
        24 to "security mode rejected, unspecified", 26 to "non-5G authentication unacceptable", 27 to "N1 mode not allowed", 28 to "restricted service area",
        31 to "redirection to EPC required", 36 to "IAB-node operation not authorized", 43 to "LADN not available", 62 to "no network slices available",
        65 to "maximum number of PDU sessions reached", 67 to "insufficient resources for specific slice and DNN",
        69 to "insufficient resources for specific slice", 71 to "ngKSI already in use", 72 to "non-3GPP access to 5GCN not allowed",
        73 to "serving network not authorized", 74 to "temporarily not authorized for this SNPN", 75 to "permanently not authorized for this SNPN",
        76 to "not authorized for this CAG or authorized for CAG cells only", 77 to "wireline access area not allowed",
        78 to "PLMN not allowed to operate at the present UE location", 79 to "UAS services not allowed",
        80 to "disaster roaming for the determined PLMN not allowed", 81 to "selected N3IWF is not compatible with the allowed NSSAI",
        82 to "selected TNGF is not compatible with the allowed NSSAI", 90 to "payload was not forwarded",
        91 to "DNN not supported or not subscribed in the slice", 92 to "insufficient user-plane resources for the PDU session",
        93 to "onboarding services terminated", 94 to "user plane positioning not authorized",
    ) + NasLte.PROTOCOL_ERRORS

    /** Table 9.11.4.2.1. */
    private val SM_CAUSES = mapOf(
        8 to "operator determined barring", 26 to "insufficient resources", 27 to "missing or unknown DNN", 28 to "unknown PDU session type",
        29 to "user authentication or authorization failed", 31 to "request rejected, unspecified", 32 to "service option not supported",
        33 to "requested service option not subscribed", 34 to "service option temporarily out of order", 35 to "PTI already in use",
        36 to "regular deactivation", 37 to "5GS QoS not accepted", 38 to "network failure", 39 to "reactivation requested",
        41 to "semantic error in the TFT operation", 42 to "syntactical error in the TFT operation", 43 to "invalid PDU session identity",
        44 to "semantic errors in packet filters", 45 to "syntactical errors in packet filters", 46 to "out of LADN service area", 47 to "PTI mismatch",
        50 to "PDU session type IPv4 only allowed", 51 to "PDU session type IPv6 only allowed", 54 to "PDU session does not exist",
        57 to "PDU session type IPv4v6 only allowed", 58 to "PDU session type Unstructured only allowed", 59 to "unsupported 5QI value",
        61 to "PDU session type Ethernet only allowed", 67 to "insufficient resources for specific slice and DNN", 68 to "not supported SSC mode",
        69 to "insufficient resources for specific slice", 70 to "missing or unknown DNN in a slice", 81 to "invalid PTI value",
        82 to "maximum data rate per UE for user-plane integrity protection is too low", 83 to "semantic error in the QoS operation",
        84 to "syntactical error in the QoS operation", 85 to "invalid mapped EPS bearer identity", 86 to "UAS services not allowed",
    ) + NasLte.PROTOCOL_ERRORS

    private val SECURITY = listOf("plain", "integrity protected", "integrity protected and ciphered", "integrity protected, new security context", "integrity protected and ciphered, new security context")

    private const val MM = 0x7E
    private const val SM = 0x2E

    private fun u8(b: ByteArray, at: Int) = b[at].toInt() and 0xFF

    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())

    private fun rest(parts: MutableList<AsnNode>, message: ByteArray, from: Int, name: String = "informationElements") {
        if (from < message.size) parts += leaf(name, AsnSchema.hex(message.copyOfRange(from, message.size)))
    }
}
