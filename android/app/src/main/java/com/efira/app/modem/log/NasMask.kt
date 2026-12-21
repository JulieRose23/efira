package com.efira.app.modem.log

import com.efira.app.modem.asn1.NasGsm
import com.efira.app.modem.asn1.NasLte
import com.efira.app.modem.asn1.NasNr
import com.efira.app.modem.asn1.NasTrace
import com.efira.app.modem.asn1.UePolicy
import com.efira.app.modem.qc.L3Layer

/**
 * Walks a NAS message (LTE, 5G, 2G and 3G, SMS and calls included) field by field for a [Work] to mask. Elements are
 * matched by the names the decoders give them: [KEPT] ones stay, identities are replaced, and everything else is zeroed
 * (SMS text, a call's number, addresses, key halves), as are the parts the decoders don't read. Lengths stay, so the
 * message still decodes as before.
 */
internal object NasMask {
    enum class Kind { LTE, NR, GSM }

    fun kind(layer: L3Layer): Kind? = when (layer) {
        L3Layer.LTE_EMM, L3Layer.LTE_ESM -> Kind.LTE
        L3Layer.NR_MM, L3Layer.NR_SM -> Kind.NR
        L3Layer.GMM, L3Layer.GSM_SM, L3Layer.GSM_MM, L3Layer.GSM_CC, L3Layer.SMS, L3Layer.SS -> Kind.GSM
        else -> null
    }

    /** Decodable length of [message]: all of it, or up to an element that overruns (logs may truncate or append). */
    fun length(message: ByteArray, kind: Kind, uplink: Boolean?): Int {
        val fields = fields(message, kind, uplink) ?: return message.size
        return if (fields.done) message.size else fields.end
    }

    private fun fields(message: ByteArray, kind: Kind, uplink: Boolean?, contained: Boolean = false): Fields? {
        val fields = Fields()
        val tree = when (kind) {
            Kind.LTE -> NasLte.decode(message, uplink, fields)
            Kind.NR -> NasNr.decode(message, fields, contained)
            Kind.GSM -> NasGsm.decode(message, uplink, fields)
        }
        return fields.takeIf { tree != null }
    }

    /**
     * Walks [message], whose bits start at [base] in [work]; false (nothing done) if it isn't a [kind] message.
     * [contained]: a 5G message read from a NAS message container.
     */
    fun walk(message: ByteArray, kind: Kind, uplink: Boolean?, work: Work, base: Int = 0, contained: Boolean = false): Boolean {
        Walk(message, kind, uplink, work, base, contained = contained).go(fields(message, kind, uplink, contained) ?: return false)
        return true
    }

    private class Field(val name: String, val at: Int, val size: Int, val upper: Boolean?)

    private class Fields : NasTrace {
        val all = ArrayList<Field>()
        var end = 0
        var done = false
        override fun element(name: String, at: Int, size: Int) {
            all += Field(name, at, size, null)
            end = maxOf(end, at + size)
        }

        override fun half(name: String, at: Int, upper: Boolean) {
            all += Field(name, at, 0, upper)
        }

        override fun end(at: Int) {
            end = maxOf(end, at)
        }

        override fun done() {
            done = true
        }
    }

    /**
     * [policy]: a UE policy message (UePolicy), whose fields go through [policyElement]. A nested message is walked only
     * where its decoder reads one, so what the decoder leaves as bytes is zeroed whole.
     */
    private class Walk(val message: ByteArray, val kind: Kind, val uplink: Boolean?, val work: Work, val base: Int, val policy: Boolean = false, val contained: Boolean = false) {
        private fun u8(at: Int) = message[at].toInt() and 0xFF
        private fun bits(rule: Rule, at: Int, size: Int) {
            if (size > 0) work.bits(rule, base + at * 8, size * 8)
        }

        fun go(fields: Fields) {
            for (field in fields.all) {
                if (field.upper != null) {
                    if (field.name !in KEPT) work.bits(Rule.ZERO, base + field.at * 8 + (if (field.upper) 0 else 4), 4)
                } else {
                    element(field.name, field.at, field.size, fields)
                }
            }
            bits(Rule.ZERO, fields.end, message.size - fields.end)
        }

        private fun element(name: String, at: Int, size: Int, fields: Fields) {
            if (policy) return policyElement(name, at, size)
            when (name) {
                in KEPT -> bits(Rule.KEEP, at, size)
                "epsMobileIdentity", "guti", "additionalGuti", "oldGuti", "mobileIdentity", "sTmsi", "msIdentity", "m-TMSI", "imeisv", "nonImeisvPei", "additionalMobileIdentity", "ptmsi", "allocatedPtmsi" ->
                    if (kind == Kind.NR) identity5g(at, size) else if (kind == Kind.LTE && size >= 11 && u8(at) and 7 == 6) guti(at, size) else identity(at, size)
                "taiList" -> taiList(at, size)
                "lastVisitedRegisteredTai", "oldLocationAreaIdentification", "locationAreaIdentification", "routingAreaIdentification", "oldRoutingAreaIdentification",
                "additionalOldRoutingAreaIdentification" -> area(name, at, size)
                "accessPointName", "dnn" -> bits(Rule.APN, at, size)
                "universalTimeAndLocalTimeZone" -> bits(Rule.TIME, at, size)
                "pdnAddress", "pduAddress", "suggestedInterfaceIdentifier" -> address(at, size, 1)
                "pdpAddress", "requestedPdpAddress", "offeredPdpAddress" -> address(at, size, 2)
                "protocolConfigurationOptions", "extendedProtocolConfigurationOptions" -> options(at, size)
                "sNssai", "alternativeSNssai" -> head(at, size, 1)
                "allowedNssai", "requestedNssai", "configuredNssai", "pendingNssai" -> nssai(at, size)
                "esmMessageContainer" -> if (NasLte.isEsm(message.copyOfRange(at, at + size))) inside(Kind.LTE, at, size) else bits(Rule.ZERO, at, size)
                "epsNasMessageContainer" -> inside(Kind.LTE, at, size)
                "payloadContainer" -> payload(at, size, fields)
                // LTE and 2G: an SMS; 5G: the whole message it was sent ciphered in, plain in a security mode complete.
                "nasMessageContainer" -> when {
                    kind != Kind.NR -> inside(Kind.GSM, at, size)
                    !contained && NasNr.opensContainer(message.copyOfRange(at, at + size)) -> inside(Kind.NR, at, size, contained = true)
                    else -> bits(Rule.ZERO, at, size)
                }
                "cpUserData" -> relay(at, size)
                "tpdu" -> {
                    tpAddress(at, size)?.let(work::identity)
                    // Only the message type (TP-MTI: submit, deliver, report) stays.
                    if (size > 0) work.bits(Rule.ZERO, base + at * 8, 6)
                    bits(Rule.ZERO, at + 1, size - 1)
                }
                "rpOriginatorAddress", "rpDestinationAddress", "callingPartyBcdNumber", "calledPartyBcdNumber", "redirectingPartyBcdNumber", "connectedNumber" -> {
                    val kept = if (size > 0 && u8(at) and 0x80 == 0) 2 else 1
                    if (size > kept) work.identity(Digits.bcd(message, at + kept, at + size))
                    head(at, size, kept)
                }
                "cause" -> head(at, size, if (size > 0 && u8(at) and 0x80 == 0) 3 else 2)
                else -> bits(Rule.ZERO, at, size)
            }
        }

        /** Keeps the first [kept] octets, zeroes the rest. */
        private fun head(at: Int, size: Int, kept: Int) = bits(Rule.ZERO, at + kept, size - kept)

        /** A network-assigned address: its type (first [kept] octets) stays; the address is reported and zeroed. */
        private fun address(at: Int, size: Int, kept: Int) {
            if (size > kept) work.address(message.copyOfRange(at + kept, at + size))
            head(at, size, kept)
        }

        /**
         * The number an SMS comes from or goes to (TP-OA, TP-DA, TP-RA: digit count, type, digits): a delivered message
         * or report from the network, or a submitted one from the phone; null for others and for alphanumeric senders.
         */
        private fun tpAddress(at: Int, size: Int): String? {
            if (size < 4) return null
            val kind = u8(at) and 3
            val from = when {
                kind == 0 && uplink != true -> at + 1
                kind == 1 && uplink != false -> at + 2
                kind == 2 && uplink != true -> at + 2
                else -> return null
            }
            val digits = u8(from)
            val end = from + 2 + (digits + 1) / 2
            if (end > at + size || u8(from + 1) shr 4 and 7 == 5) return null
            return Digits.bcd(message, from + 2, end).take(digits)
        }

        /** A nested message, walked as [kind]; zeroed if it doesn't decode. */
        private fun inside(kind: Kind, at: Int, size: Int, contained: Boolean = false) {
            if (!walk(message.copyOfRange(at, at + size), kind, uplink, work, base + at * 8, contained)) bits(Rule.ZERO, at, size)
        }

        private fun payload(at: Int, size: Int, fields: Fields) {
            val type = fields.all.lastOrNull { it.name == "payloadContainerType" && it.at < at }?.let { u8(it.at) and 0x0F }
            when (type) {
                1 -> if (NasNr.isSessionMessage(message.copyOfRange(at, at + size))) inside(Kind.NR, at, size) else bits(Rule.ZERO, at, size)
                2 -> inside(Kind.GSM, at, size)
                5 -> policy(at, size)
                else -> bits(Rule.ZERO, at, size)
            }
        }

        /** A UE policy message (URSP rules), its fields masked by [policyElement]. */
        private fun policy(at: Int, size: Int) {
            val inner = message.copyOfRange(at, at + size)
            val fields = Fields()
            if (UePolicy.decode(inner, fields) == null) return bits(Rule.ZERO, at, size)
            Walk(inner, kind, uplink, work, base + at * 8, policy = true).go(fields)
        }

        /**
         * A UE policy value. What a rule matches and where it routes are the operator's, the same for all
         * subscribers (PLMN, section codes, precedences, ports, slice types, Android's capabilities), so they stay.
         * Masked: anything that may name a company (DNN, FQDN, address, a non-Android app id, which operator slice), a
         * place (location criteria) or a day (time window). ANDSP (Wi-Fi networks and their locations) is zeroed whole,
         * as is anything that doesn't decode.
         */
        private fun policyElement(name: String, at: Int, size: Int) {
            when (name) {
                in POLICY_KEPT -> bits(Rule.KEEP, at, size)
                "dnn", "destinationFqdn" -> bits(Rule.APN, at, size)
                "sNssai" -> head(at, size, 1)
                "osAppId" -> bits(if (UePolicy.ANDROID_APP_IDS.matches(String(message, at, size, Charsets.US_ASCII))) Rule.KEEP else Rule.ZERO, at, size)
                else -> bits(Rule.ZERO, at, size)
            }
        }

        /** An SMS relay-layer (RP) message: its own header, then its parts by name. */
        private fun relay(at: Int, size: Int) {
            val inner = message.copyOfRange(at, at + size)
            val fields = Fields()
            if (size < 2) return bits(Rule.ZERO, at, size)
            NasGsm.relay("", inner, fields)
            Walk(inner, Kind.GSM, uplink, work, base + at * 8).go(fields)
        }

        // ── Identities ────────────────────────────────────────────────

        /** A GUTI: the PLMN stays; the MME identifiers and M-TMSI are replaced as in RRC. */
        private fun guti(at: Int, size: Int) {
            bits(Rule.TMSI, at + 4, 2)
            bits(Rule.TMSI, at + 6, 1)
            bits(Rule.TMSI, at + 7, 4)
            bits(Rule.ZERO, at + 11, size - 11)
        }

        /** An IMSI or IMEI: the type stays, the digits are reported and zeroed. A TMSI is replaced. */
        private fun identity(at: Int, size: Int) {
            if (size == 0) return
            if (u8(at) and 7 == 4 && size == 5) return bits(Rule.TMSI, at + 1, 4)
            if (u8(at) and 7 in 1..3) work.identity(Digits.bcd(message, at + 1, at + size, first = u8(at) shr 4))
            work.bits(Rule.ZERO, base + at * 8, 4)
            bits(Rule.ZERO, at + 1, size - 1)
        }

        private fun identity5g(at: Int, size: Int) {
            if (size == 0) return
            when {
                // SUCI: PLMN and protection scheme stay; not the routing indicator (may name a region) or the number.
                u8(at) and 7 == 1 && u8(at) shr 4 and 7 == 0 && size >= 8 -> {
                    // The null scheme leaves the IMSI in clear: the PLMN, then the MSIN.
                    if (u8(at + 6) and 0x0F == 0) work.identity(Digits.plmn(message, at + 1) + Digits.bcd(message, at + 8, at + size))
                    bits(Rule.ZERO, at + 4, 2)
                    bits(Rule.ZERO, at + 8, size - 8)
                }
                u8(at) and 7 == 2 && size >= 11 -> {
                    bits(Rule.AMF, at + 4, 3)
                    bits(Rule.TMSI, at + 7, 4)
                    bits(Rule.ZERO, at + 11, size - 11)
                }
                u8(at) and 7 == 4 && size >= 7 -> {
                    bits(Rule.AMF_TMSI, at + 1, 6)
                    bits(Rule.ZERO, at + 7, size - 7)
                }
                else -> {
                    // IMEI and IMEISV are reported; any other type is only zeroed.
                    if (u8(at) and 7 == 3 || u8(at) and 7 == 5) work.identity(Digits.bcd(message, at + 1, at + size, first = u8(at) shr 4))
                    work.bits(Rule.ZERO, base + at * 8, 4)
                    bits(Rule.ZERO, at + 1, size - 1)
                }
            }
        }

        // ── Areas ─────────────────────────────────────────────────────

        private fun area(name: String, at: Int, size: Int) {
            val tracking = name == "lastVisitedRegisteredTai"
            val code = if (tracking && kind == Kind.NR) 3 else 2
            if (size < 3 + code) return bits(Rule.ZERO, at, size)
            bits(if (tracking) Rule.AREA else Rule.LOCATION_AREA, at + 3, code)
            bits(Rule.ZERO, at + 3 + code, size - 3 - code)
        }

        /** A TAI list: type 0 (one PLMN, listed TACs), 1 (one PLMN, consecutive TACs), 2 (each TAC with its PLMN). */
        private fun taiList(from: Int, size: Int) {
            val code = if (kind == Kind.NR) 3 else 2
            val end = from + size
            var at = from
            while (at < end) {
                val count = (u8(at) and 0x1F) + 1
                val kind = u8(at) shr 5 and 3
                val length = when (kind) {
                    0 -> 3 + count * code
                    1 -> 3 + code
                    2 -> count * (3 + code)
                    else -> break
                }
                if (at + 1 + length > end) break
                when (kind) {
                    0 -> repeat(count) { bits(Rule.AREA, at + 4 + it * code, code) }
                    1 -> bits(Rule.AREA, at + 4, code)
                    else -> repeat(count) { bits(Rule.AREA, at + 4 + it * (3 + code), code) }
                }
                at += 1 + length
            }
            bits(Rule.ZERO, at, end - at)
        }

        // ── Sessions ──────────────────────────────────────────────────

        /** Slices: the type (SST) stays; the differentiator may identify a company's own slice. */
        private fun nssai(from: Int, size: Int) {
            val end = from + size
            var at = from
            while (at < end) {
                val length = u8(at)
                if (at + 1 + length > end) break
                bits(Rule.ZERO, at + 2, length - 1)
                at += 1 + length
            }
            bits(Rule.ZERO, at, end - at)
        }

        /**
         * Protocol configuration options: IDs and lengths stay; values are zeroed (addresses, passwords) unless the ID
         * is in [KEPT_OPTIONS].
         */
        private fun options(from: Int, size: Int) {
            val end = from + size
            var at = from + 1
            while (at + 3 <= end) {
                val id = (u8(at) shl 8) or u8(at + 1)
                val length = u8(at + 2)
                // An unknown ID's length may be two octets, so where the next one starts is unknown: stop. The phone's
                // two 5G support flags (QoS rules and flows with two-octet lengths) have a one-octet length, no value.
                val flags = uplink == true && (id == 0x0023 || id == 0x0024)
                if (id > 0x0022 && id !in PROTOCOLS && id < 0xFF00 && !flags || at + 3 + length > end) break
                if (id !in KEPT_OPTIONS) bits(Rule.ZERO, at + 3, length)
                at += 3 + length
            }
            if (at < end) bits(Rule.ZERO, at, end - at)
        }
    }

    /**
     * Kept PCO IDs: IM CN subsystem flag, bearer control mode, address allocation methods, MTUs, P-CSCF re-selection,
     * 3GPP PS data off, local addresses in TFTs, two-octet QoS lengths supported.
     */
    private val KEPT_OPTIONS = setOf(0x0002, 0x0005, 0x000A, 0x000B, 0x0010, 0x0011, 0x0012, 0x0015, 0x0017, 0x0023, 0x0024)

    /** UE policy values kept whole (see policyElement). */
    private val POLICY_KEPT = setOf(
        "procedureTransactionIdentity", "plmn", "upsc", "precedence", "osId", "protocolIdentifier", "remotePort", "remotePortRange", "typeOfService",
        "cTagPcpDei", "sTagPcpDei", "ethertype", "connectionCapabilities", "sscMode", "pduSessionType", "preferredAccessType", "pduSessionPairId", "rsn",
        "instructionOrder", "updsCause", "uePolicyClassmark", "ueOsId", "uePolicyNetworkClassmark", "requestedUePolicies",
    )

    /** LCP, PAP, CHAP, IPCP. */
    private val PROTOCOLS = setOf(0xC021, 0xC023, 0xC223, 0x8021)

    /**
     * Elements that say nothing of who, whom or where: types, results, causes, timers, capabilities, QoS, net name.
     * Each element kept under these names is listed, by protocol, message type and identifier, in the test
     * `NasKeptElementsTest`.
     */
    internal val KEPT = setOf(
        // LTE
        "epsAttachType", "nasKeySetIdentifier", "ueNetworkCapability", "epsAttachResult", "t3412Value", "t3402Value", "t3423Value", "t3346Value", "t3442Value", "t3448Value", "t3447Value",
        "t3412ExtendedValue", "t3324Value", "extendedDrxParameters", "emmCause", "extendedEmmCause", "esmCause", "epsUpdateType", "epsUpdateResult", "identityType",
        "selectedNasSecurityAlgorithms", "replayedUeSecurityCapabilities", "replayedUeAdditionalSecurityCapability", "ueAdditionalSecurityCapability", "imeisvRequest", "serviceType",
        "csfbResponse", "detachType", "epsBearerContextStatus", "equivalentPlmns", "epsNetworkFeatureSupport", "additionalUpdateResult", "additionalUpdateType", "smsServicesStatus",
        "networkPolicy", "drxParameter", "msNetworkCapability", "tmsiStatus", "mobileStationClassmark2", "mobileStationClassmark3", "supportedCodecs", "voiceDomainPreference",
        "deviceProperties", "oldGutiType", "msNetworkFeatureSupport", "ueStatus", "n1UeNetworkCapability", "ueRadioCapabilityIdAvailability", "ueRadioCapabilityIdRequest",
        "ueRadioCapabilityInformationUpdateNeeded", "gprsCipheringKeySequenceNumber", "nonCurrentNativeNasKeySetIdentifier", "fullNameForNetwork", "shortNameForNetwork",
        "epsQos", "newEpsQos", "apnAmbr", "extendedApnAmbr", "linkedEpsBearerIdentity", "connectivityType", "wlanOffloadIndication", "controlPlaneOnlyIndication", "negotiatedQos", "newQos",
        "negotiatedLlcSapi", "radioPriority", "packetFlowIdentifier", "transactionIdentifier", "requestType", "pdnType", "esmInformationTransferFlag", "t3396Value", "backOffTimerValue",
        "reAttemptIndicator", "servingPlmnRateControl", "notificationIndicator",
        // 5G
        "registrationType", "ngKsi", "registrationResult", "mmCause", "deregistrationType", "networkFeatureSupport", "t3512Value", "t3502Value", "nonThreeGppDeregistrationTimer",
        "pduSessionIdentity", "mmCapability", "ueSecurityCapability", "pduSessionStatus", "s1UeNetworkCapability", "payloadContainerType", "integrityProtectionMaximumDataRate",
        "selectedPduSessionType", "selectedSscMode", "sessionAmbr", "qosFlowDescriptions", "smCause", "smCapability", "rqTimerValue", "pduSessionType", "sscMode", "micoIndication",
        "configurationUpdateIndication", "releaseAssistanceIndication", "alwaysOnPduSessionIndication", "alwaysOnPduSessionRequested", "selectedEpsNasSecurityAlgorithms",
        "additional5gSecurityInformation", "replayedS1UeSecurityCapabilities", "ueUsageSetting", "networkSlicingIndication", "nssaiInclusionMode",
        "n5gcIndication", "non3gppNwProvidedPolicies", "radioCapabilityIdDeletion", "smsIndication", "additionalConfigurationIndication",
        "priorityIndication", "maPduSessionInformation", "payloadContainerInformation", "allowedPduSessionStatus", "pduSessionReactivationResult",
        "oldPduSessionIdentity", "maximumNumberOfSupportedPacketFilters", "controlPlaneServiceType", "accessType", "allowedSscMode",
        "extended5gmmCause", "congestionReattemptIndicator", "additionalRequestResult", "additionalInformationRequested", "ueRequestType",
        "requestedExtendedDrxParameters", "negotiatedExtendedDrxParameters", "requestedT3512Value", "lowerBoundTimerValue",
        // 2G and 3G
        "attachType", "attachResult", "forceToStandby", "periodicRaUpdateTimer", "radioPriorityForSms", "radioPriorityForTom8", "gmmCause", "updateType", "updateResult", "cipheringKeySequenceNumber",
        "pdpContextStatus", "mbmsContextStatus", "uplinkDataStatus", "cipheringAlgorithm", "acReferenceNumber", "replayedMsNetworkCapability", "replayedMsRadioAccessCapability",
        "msRadioAccessCapability", "requestedReadyTimerValue", "negotiatedReadyTimerValue", "psLcsCapability", "ptmsiType", "t3302Value", "t3312ExtendedValue", "t3319Value", "t3323Value",
        "additionalNetworkFeatureSupport", "requestedMsInformation", "userPlaneIntegrityIndicator", "listOfReceiveNpduNumbers", "requestedNsapi", "requestedLlcSapi", "requestedQos",
        "requestedNewQos", "requiredQos", "linkedTi", "newRadioPriority", "tearDownIndicator", "mobileStationClassmark1", "rejectCause", "perMsT3212", "t3246Value", "locationUpdatingType",
        "additionalUpdateParameters", "cmServiceType", "priority", "pdAndSapi", "repeatIndicator", "bearerCapability", "progressIndicator", "priorityGranted", "networkCallControlCapabilities",
        "signal", "alertingPattern", "causeOfNoCli", "backupBearerCapability", "callControlCapabilities", "streamIdentifier", "ssVersionIndicator", "emergencyCategory", "allowedActions",
        "callState", "auxiliaryStates", "cpCause", "rpCause",
    )
}
