package com.efira.app.modem.asn1

import com.efira.app.modem.Pco
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * NasNr on the messages of a registration on Vodafone.de SA (SM8850), with made-up identities (IMEISV,
 * TMSIs, TAC, the UE's addresses, the CHAP values).
 */
class NasNrTest {
    private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun nr(hex: String): AsnNode = NasNr.decode(bytes(hex))!!

    private fun AsnNode.child(name: String): AsnNode = children.first { it.name == name }

    /** The fields from [name] on, as indented text. */
    private fun AsnNode.text(name: String): String = child(name).text().trimIndent()

    @Test
    fun authenticationChallengeAndAnswerRead() {
        val request = nr("7e 00 56 00 02 0000 21 515ff1ae9b0076f65d78fd710d651332 20 10 5559f98eb884800037062e895eaf4471")
        assertEquals("0", request.child("ngKsi").value)
        assertEquals("0000", request.child("abba").value)
        assertEquals("515ff1ae9b0076f65d78fd710d651332", request.child("authenticationParameterRand").value)
        assertEquals("5559f98eb884", request.child("authenticationParameterAutn").child("sqnXorAk").value)
        assertEquals("8000", request.child("authenticationParameterAutn").child("amf").value)
        assertEquals("37062e895eaf4471", request.child("authenticationParameterAutn").child("mac").value)
        assertNull(request.children.firstOrNull { it.name == "informationElements" })
        val response = nr("7e 00 57 2d 10 5658ae39ec6b01cc358a1e6dae94b982")
        assertEquals("5658ae39ec6b01cc358a1e6dae94b982", response.child("authenticationResponseParameter").value)
        // Authentication failure: the cause, then AUTS.
        val failure = nr("7e 00 59 15 30 0e 0102030405060708090a0b0c0d0e")
        assertEquals("21 (synch failure)", failure.child("mmCause").value)
        assertEquals("0708090a0b0c0d0e", failure.child("authenticationFailureParameter").child("macS").value)
    }

    @Test
    fun securityModeCompleteCarriesTheRequestPlain() {
        val complete = nr(
            "7e 00 5e  77 0009 35214365870921 43f5  71 003e" +
                " 7e 00 41 19 000b f2 62f220 c3 8002 12345678  10 09 074000008000000001  2e 02 f070  2f 02 0101  52 62f220 000102" +
                " 17 07 f070c0401980b0  18 01 00  74 0000  90  53 01 01",
        )
        assertEquals("3123456789012345", complete.child("imeisv").child("digits").value)
        val inner = complete.child("nasMessageContainer")
        assertEquals("1 (initial registration), follow-on request pending", inner.child("registrationType").value)
        assertEquals("12345678", inner.child("mobileIdentity").child("tmsi").value)
        assertEquals("262-02 TAC 258", inner.child("lastVisitedRegisteredTai").value)
        assertEquals("voice centric", inner.child("ueUsageSetting").value)
        assertEquals("0", inner.child("networkSlicingIndication").value)
    }

    @Test
    fun aRequestsContainerIsCiphered() {
        val service = nr("7e 00 4c 10 0007 f4 8002 12345678  71 0015 b0d76aace6c4252a8463076b4bf6e98a7779da4587")
        assertEquals("ciphered : b0d76aace6c4252a8463076b4bf6e98a7779da4587", service.child("nasMessageContainer").children.single().let { "${it.name} : ${it.value}" })
        val accept = nr("7e 00 4e  50 02 0600  26 02 0000")
        assertEquals("1, 2", accept.child("pduSessionStatus").value)
        assertEquals("none failed", accept.child("pduSessionReactivationResult").value)
    }

    @Test
    fun registrationAcceptNamesItsOwnElements() {
        val accept = nr("7e 00 42 01 01  54 07 00 62f220 000102  50 02 0000  34 08 03 01 11f0 03 04 11f2  a3")
        assertEquals("262-02 TAC 258", accept.child("taiList").children.single().value)
        assertEquals("none", accept.child("pduSessionStatus").value)
        assertEquals(listOf("110 (police)", "112 (fire brigade)"), accept.child("emergencyNumberList").children.map { it.value })
        // IEI A- in a registration accept is the NSSAI inclusion mode, not a session's SSC mode.
        assertEquals("D", accept.child("nssaiInclusionMode").value)
    }

    @Test
    fun aSessionsRulesFlowsBearersAndOptionsRead() {
        val accept = nr(
            "2e 02 23 c2 13  0009 09 0006 31 20 01 01 ff 09  06 0c0001 0c0001  29 0d 03 0102030405060708 0a141e28  22 01 01" +
                "  75 000f 60 000c 52 01 01 09 04 06 fefecaca0f0f  79 0009 09 20 42 01 01 09 07 01 60" +
                "  7b 003a 80 000d04 8b071e7d 000d04 8b071e7e 000310 2a010860000003000000000000000053 000310 2a010860000003000000000000000153 001002 05dc" +
                "  25 10 03 776562 08 766f6461666f6e65 02 6465",
        )
        assertEquals(
            """
            authorizedQosRules
              [0]
                identifier : 9
                operation : create new QoS rule
                defaultQosRule : yes
                packetFilters
                  [0]
                    direction : uplink only
                    identifier : 0
                    matchAll : all traffic
                precedence : 255
                qfi : 9
            """.trimIndent(),
            accept.text("authorizedQosRules"),
        )
        assertEquals(
            """
            mappedEpsBearerContexts
              [0]
                epsBearerIdentity : 6
                operation : create new EPS bearer
                epsQos
                  qci : 9
                apnAmbr
                  downlink : 4000 Mbps
                  uplink : 4000 Mbps
            """.trimIndent(),
            accept.text("mappedEpsBearerContexts"),
        )
        assertEquals("6", accept.child("qosFlowDescriptions").children.single().child("epsBearerIdentity").value)
        assertEquals("9", accept.child("qosFlowDescriptions").children.single().child("fiveQi").value)
        assertEquals(
            """
            extendedProtocolConfigurationOptions
              dnsServerIpv4Address : 139.7.30.125
              dnsServerIpv4Address : 139.7.30.126
              dnsServerIpv6Address : 2a01:860:0:300::53
              dnsServerIpv6Address : 2a01:860:0:300::153
              ipv4LinkMtu : 1500
            """.trimIndent(),
            accept.text("extendedProtocolConfigurationOptions"),
        )
        assertEquals("web.vodafone.de", accept.child("dnn").value)
    }

    @Test
    fun theRequestsOptionsSayWhatIsAsked() {
        val request = nr(
            "2e 02 23 c1 ffff 93 a1 28 01 00  7b 005c 80" +
                " c223 15 01 00 0015 10 000102030405060708090a0b0c0d0e0f  c223 15 02 00 0015 10 101112131415161718191a1b1c1d1e1f" +
                " 8021 10 01 00 0010 8106 00000000 8306 00000000  000d00 000300 000a00 000500 001000 001100 002300 002400",
        )
        assertEquals(
            """
            extendedProtocolConfigurationOptions
              chap : Challenge
                value : 000102030405060708090a0b0c0d0e0f
              chap : Response
                value : 101112131415161718191a1b1c1d1e1f
              ipcp : Configure-Request
                primaryDnsAddress : 0.0.0.0
                secondaryDnsAddress : 0.0.0.0
              dnsServerIpv4AddressRequest
              dnsServerIpv6AddressRequest
              ipAddressAllocationViaNasSignalling
              networkRequestedBearerControlSupport
              ipv4LinkMtuRequest
              localAddressInTftSupport
              qosRulesWithTwoOctetLengthSupport
              qosFlowDescriptionsWithTwoOctetLengthSupport
            """.trimIndent(),
            request.text("extendedProtocolConfigurationOptions"),
        )
    }

    @Test
    fun aVoiceRuleShowsItsFilters() {
        // A made-up IMS session rule: SIP to and from the P-CSCF, and all downlink traffic.
        val rules = NasNr.qosRules("authorizedQosRules", bytes("02 001f 22  31 17 21 2a0108f004000954000000000000001c 80 30 11 50 13c4  12 01 01  0a 01"))
        assertEquals(
            """
            authorizedQosRules
              [0]
                identifier : 2
                operation : create new QoS rule
                packetFilters
                  [0]
                    direction : bidirectional
                    identifier : 1
                    ipv6RemoteAddress : 2a01:8f0:400:954::1c/128
                    protocolIdentifier : 17 (UDP)
                    remotePort : 5060
                  [1]
                    direction : downlink only
                    identifier : 2
                    matchAll : all traffic
                precedence : 10
                qfi : 1
            """.trimIndent(),
            rules.text(),
        )
        // All zeroes (as in an anonymous copy) do not decode as a rule.
        assertEquals("000000000000", NasNr.qosRules("authorizedQosRules", bytes("000000000000")).value)
    }

    @Test
    fun theNetworksQosRulesInOptionsHaveATwoOctetLength() {
        // Downlink container 0x0023 carries the rules with a two-octet length; the P-CSCF after it still decodes.
        val options = ConfigurationOptions.decode("extendedProtocolConfigurationOptions", bytes("80 0023 0009 09 0006 31 20 01 01 ff 09  000110 2a0108f004000954000000000000001c"), uplink = false)
        assertEquals(listOf("qosRules", "pcscfIpv6Address"), options.children.map { it.name })
        assertEquals("2a01:8f0:400:954::1c", options.children[1].value)
        assertEquals(listOf("2a01:8f0:400:954::1c"), Pco.pcscf(options))
        assertEquals(listOf("2a01:8f0:400:954::1c"), Pco.pcscf(bytes("80 0023 0009 09 0006 31 20 01 01 ff 09  000110 2a0108f004000954000000000000001c")))
    }

    @Test
    fun pppAnswersAndPasswordsRead() {
        val options = ConfigurationOptions.decode(
            "protocolConfigurationOptions",
            bytes("80  8021 10 03 00 0010 8106 0a000001 8306 0a000002  c023 0e 01 00 000e 04 75736572 04 70617373  000c04 0a010203"),
            uplink = null,
        )
        assertEquals(
            """
            protocolConfigurationOptions
              ipcp : Configure-Nak
                primaryDnsAddress : 10.0.0.1
                secondaryDnsAddress : 10.0.0.2
              pap : Authenticate-Request
                peerId : user
                password : pass
              pcscfIpv4Address : 10.1.2.3
            """.trimIndent(),
            options.text(),
        )
    }

    @Test
    fun aMappedBearersQosTftAndExtendedAmbrRead() {
        // A voice bearer mapped to LTE (made-up addresses and ports): QCI 1 at 53 kbps each way, one UDP filter for
        // the call, an extended APN-AMBR, RQ timer off.
        val command = nr(
            "2e 05 08 cb 56 e0 75 0033 70 0030 43 01 05 01 35353535 03 1e" +
                " 21 31 01 1a 3011 21 20010db8000000000000000000000001 80 501f90 40c35a" +
                " 05 06 04087a04087a",
        )
        assertEquals("deactivated", command.child("rqTimerValue").value)
        val bearer = command.child("mappedEpsBearerContexts").child("[0]")
        assertEquals(
            """
            epsQos
              qci : 1
              mbrUplink : 53 Kbps
              mbrDownlink : 53 Kbps
              gbrUplink : 53 Kbps
              gbrDownlink : 53 Kbps
            """.trimIndent(),
            bearer.text("epsQos"),
        )
        assertEquals(
            """
            trafficFlowTemplate
              operation : create new TFT
              packetFilters
                [0]
                  direction : bidirectional
                  identifier : 1
                  precedence : 1
                  protocolIdentifier : 17 (UDP)
                  ipv6RemoteAddress : 2001:db8::1/128
                  remotePort : 8080
                  localPort : 50010
            """.trimIndent(),
            bearer.text("trafficFlowTemplate"),
        )
        assertEquals("34720 Mbps", bearer.child("extendedApnAmbr").child("downlink").value)
    }

    @Test
    fun anSmsOverNasReadsInsideItsTransport() {
        val transport = nr("7e 00 67 02 00 1b  39 01 18  00 19 00 06 91 2143658709  0d 010f038188f8000004d4f29c0e")
        assertEquals("2 (SMS)", transport.child("payloadContainerType").value)
        val sms = transport.child("payloadContainer")
        assertEquals("0x01 (CP-Data)", sms.child("messageType").value)
        assertEquals("0 (RP-DATA, MS to network)", sms.child("cpUserData").child("rpMessageType").value)
    }

    @Test
    fun aRegistrationRequestsPolicyStateReads() {
        // The UE reports its UE policy sections (network 001-01, UPSC 1234) alongside a registration.
        val request = nr("7e 00 41 71 000b f200f11001004112345678 2e 04 f070f0f0 85 7b 000d 02 04 0007 0005 00f110 04d2 01 00")
        assertEquals("5 (UE policy container)", request.child("payloadContainerType").value)
        val sublist = request.child("payloadContainer").child("upsiSublist")
        assertEquals("001-01", sublist.child("plmn").value)
        assertEquals("1234", sublist.child("upscs").value)
    }

    @Test
    fun aReplayOfTheWholeS1NetworkCapabilityReadsAsOne() {
        // The network echoes all seven octets of the UE's S1 network capability, not five of security capabilities.
        val command = nr("7e 00 5d 11 02 04 f070f0f0 57 11 19 07 f0f0c040198030")
        val replayed = command.child("replayedS1UeSecurityCapabilities")
        assertEquals("supported", replayed.child("n1Mode").value)
        assertEquals("supported", replayed.child("dcnr").value)
        assertNull(replayed.children.firstOrNull { it.name == "gea" || it.name == "more" })
    }

    @Test
    fun smallSessionAndBearerElementsRead() {
        val request = nr("2e 05 01 c1 ffff")
        assertEquals("full data rate", request.child("integrityProtectionMaximumDataRate").child("uplink").value)
        val accept = nr("7e 00 42 01 01 60 02 6000")
        assertEquals("EBI 5, EBI 6", accept.child("epsBearerContextStatus").value)
    }

    @Test
    fun allRemaining5gmmAnd5gsmMessagesDecode() {
        // 0x43 Registration Complete with SOR UE acknowledgement (IEI 0x73).
        val regComplete = nr("7e 00 43  73 0011 01 00112233445566778899aabbccddeeff")
        assertEquals("UE acknowledgement", regComplete.child("sorTransparentContainer").child("dataType").value)
        assertEquals("00112233445566778899aabbccddeeff", regComplete.child("sorTransparentContainer").child("sorMacIue").value)
        assertNull(regComplete.children.firstOrNull { it.name == "informationElements" })

        // 0x4F Control Plane Service Request with CIoT small data container (IEI 0x6F) and PDU session status.
        val cpService = nr("7e 00 4f 18  6f 03 01 abcd  50 02 0200")
        assertEquals("0 (mobile originating request)", cpService.child("controlPlaneServiceType").value)
        assertEquals("1", cpService.child("ngKsi").value)
        assertEquals("control plane user data", cpService.child("ciotSmallDataContainer").child("dataType").value)
        assertEquals("1", cpService.child("ciotSmallDataContainer").child("pduSessionIdentity").value)
        assertEquals("1", cpService.child("pduSessionStatus").value)

        // 0x65 Notification (3GPP access) & 0x66 Notification Response.
        val notif = nr("7e 00 65 01")
        assertEquals("1 (3GPP access)", notif.child("accessType").value)
        val notifResp = nr("7e 00 66  50 02 0400")
        assertEquals("2", notifResp.child("pduSessionStatus").value)

        // 0xC5 / 0xC6 / 0xC7 PDU Session Authentication Command / Complete / Result (EAP-AKA').
        val authCmd = nr("2e 01 03 c5  0006 01 07 0006 32 aa")
        assertEquals("1 (Request)", authCmd.child("eapMessage").child("code").value)
        assertEquals("50 (EAP-AKA')", authCmd.child("eapMessage").child("type").value)
        val authRes = nr("2e 01 03 c7  78 0004 03 07 0004")
        assertEquals("3 (Success)", authRes.child("eapMessage").child("code").value)

        // 0xC3 PDU Session Establishment Reject with back-off timer, allowed SSC mode, and both re-attempt indicators.
        val smReject = nr("2e 01 04 c3 1a  37 01 a5  f3  61 01 03  1d 01 03")
        assertEquals("26 (insufficient resources)", smReject.child("smCause").value)
        assertEquals("5 min", smReject.child("backOffTimerValue").value)
        assertEquals("SSC 1, SSC 2", smReject.child("allowedSscMode").value)
        assertEquals("all PLMNs", smReject.child("congestionReattemptIndicator").child("abo").value)
        assertEquals("current access type", smReject.child("congestionReattemptIndicator").child("catbo").value)
        assertEquals("not allowed in S1 mode", smReject.child("reAttemptIndicator").child("ratc").value)
        assertEquals("not allowed in equivalent PLMNs", smReject.child("reAttemptIndicator").child("eplmnc").value)
    }

    private fun ascii(text: String) = text.toByteArray().joinToString("") { "%02x".format(it) }

    @Test
    fun theDnRequestContainerIsAnIdentityNotARate() {
        val nai = "alice.smith@corp-vpn.example"
        val request = nr("2e 05 01 c1 ffff 91 a1 39 %02x ${ascii(nai)}".format(nai.length))
        assertEquals(nai, request.child("smPduDnRequestContainer").child("dnSpecificIdentity").value)
        assertNull(request.children.firstOrNull { it.name == "servingPlmnRateControl" })
        // Zeroed, as in the anonymous copy: hex, never a number.
        val zeroed = nr("2e 05 01 c1 ffff 39 04 00000000")
        assertEquals("00000000", zeroed.child("smPduDnRequestContainer").child("dnSpecificIdentity").value)
    }

    @Test
    fun eachSessionMessageReadsItsOwnIdentifiers() {
        assertEquals("100 PDUs / 6 min", nr("2e 01 01 c2 11 0000 06 06 0032 06 0020  18 02 0064").child("servingPlmnRateControl").value)
        assertEquals("unrestricted", nr("2e 01 01 cb  1e 02 ffff").child("servingPlmnRateControl").value)
        assertEquals("65534 PDUs / 6 min", nr("2e 01 01 cb  1e 02 fffe").child("servingPlmnRateControl").value)
        assertEquals("abcd", nr("2e 01 01 cb  74 0002 abcd").child("portManagementInformationContainer").value)
        // 0x73 and 0x70 differ between the modification request and the establishment accept.
        val accept = "2e 01 01 c2 11 0000 06 06 0032 06 0020"
        assertEquals("05", nr("2e 01 01 c9  73 0001 05").child("nonThreeGppDelayBudget").value)
        assertEquals("05", nr("$accept  73 0001 05").child("protocolDescription").value)
        assertEquals("00", nr("2e 01 01 c1 ffff  70 0001 00").child("requestedMbsContainer").value)
        assertEquals("00", nr("$accept  70 0001 00").child("n3qai").value)
        assertEquals("1 (3GPP access)", nr("2e 01 01 d3 24  d1").child("accessType").value)
        // No 0x3C or 0x7D in a modification command.
        val command = nr("2e 01 01 cb  3c 01 01  7d 0001 00")
        assertEquals("01", command.child("element 0x3c").value)
        assertEquals("00", command.child("element 0x7d").value)
        assertEquals("010203", nr("2e 01 01 d8  0003 010203").child("serviceLevelAaContainer").value)
    }

    @Test
    fun anUndescribedMessageStaysBytes() {
        val session = nr("2e 01 01 e0  39 02 4142")
        assertEquals(listOf("extendedProtocolDiscriminator", "pduSessionIdentity", "procedureTransactionIdentity", "messageType", "informationElements"), session.children.map { it.name })
        // A relay key request (0x69): its parameters are not read as a back-off timer or any other element.
        val relay = nr("7e 00 69  01 00 37 10 ${ascii("remote-ue@relay.example")}")
        assertEquals(listOf("extendedProtocolDiscriminator", "securityHeaderType", "messageType", "informationElements"), relay.children.map { it.name })
        // A described message that ends early: what a later release adds is framed, not named.
        val status = nr("7e 00 64 6f  37 01 a5")
        assertEquals("a5", status.child("element 0x37").value)
        for (head in listOf("7e 00 5b 01", "7e 00 5c 0001 f0", "7e 00 50 01 01 0004 03000004")) assertEquals("a5", nr("$head  37 01 a5").child("element 0x37").value)
        assertEquals("a5", nr("2e 01 01 d6 6f  37 01 a5").child("element 0x37").value)
    }

    @Test
    fun structured5gmmIesDecodeCleanly() {
        // Registration Accept with rejected NSSAI (IEI 0x11), reactivation error cause (IEI 0x72), LADN info (IEI 0x79),
        // service area list (IEI 0x27), CAG info (IEI 0x75), and extended DRX (IEI 0x6E).
        val accept = nr(
            "7e 00 42 01 01" +
                " 11 02 10 02" +
                " 72 0002 05 5c" +
                " 79 000e 05 04 6c61646e 07 00 62f220 000102" +
                " 27 07 00 62f220 000103" +
                " 75 0009 08 62f220 01 00000007" +
                " 6e 01 12",
        )
        assertEquals("URLLC", accept.child("rejectedNssai").child("[0]").child("sNssai").value)
        assertEquals("5", accept.child("pduSessionReactivationResultErrorCause").child("[0]").child("pduSessionIdentity").value)
        assertEquals("ladn", accept.child("ladnInformation").child("[0]").child("dnn").value)
        assertEquals("allowed", accept.child("serviceAreaList").child("[0]").child("allowedType").value)
        assertEquals("00000007", accept.child("cagInformationList").child("[0]").child("cagIds").value)
        assertEquals("NR 10.24 s, E-UTRA 20.48 s", accept.child("negotiatedExtendedDrxParameters").child("eDrxCycle").value)

        // UL NAS Transport with multiple payloads (type 15): nested 5GSM Status.
        val multi = nr("7e 00 67 0f 0009 01 0006 01 2e 01 00 d6 6f")
        assertEquals("15 (multiple payloads)", multi.child("payloadContainerType").value)
        val nested = multi.child("payloadContainer").child("[0]").child("payloadContainer")
        assertEquals("111 (protocol error, unspecified)", nested.child("smCause").value)
    }

    private val registration = "7e 00 41 09 000b f2 00f110 00 0000 00000000"
    private val service = "7e 00 4c 00 0007 f4 0000 00000000"

    private fun value(hex: String, vararg path: String): String? = path.fold(nr(hex)) { node, name -> node.child(name) }.value

    @Test
    fun eachTableReadsTheSpecifiedValues() {
        // Control plane service type (§9.11.3.18D): 0–3, bit 4 spare.
        assertEquals("1 (mobile terminating request)", value("7e 00 4f 01", "controlPlaneServiceType"))
        assertEquals("3 (emergency services fallback)", value("7e 00 4f 03", "controlPlaneServiceType"))
        assertEquals("4", value("7e 00 4f 04", "controlPlaneServiceType"))
        assertEquals("7", value("7e 00 4f 0f", "controlPlaneServiceType"))
        // UE request type (§9.11.3.76).
        assertEquals("1 (NAS signalling connection release)", value("$registration 29 01 01", "ueRequestType"))
        assertEquals("2 (rejection of paging)", value("$registration 29 01 02", "ueRequestType"))
        assertEquals("3", value("$registration 29 01 03", "ueRequestType"))
        // Paging restriction (§9.11.3.77): the bitmap only for types 3 and 4, a set bit = paging not restricted.
        val all = nr("$service 28 01 01").child("pagingRestriction")
        assertEquals(listOf("restrictionType : 1 (all paging is restricted)"), all.children.map { "${it.name} : ${it.value}" })
        assertEquals("2 (all paging is restricted except for voice service)", value("$service 28 01 02", "pagingRestriction", "restrictionType"))
        val sessions = nr("$service 28 03 03 2000").child("pagingRestriction")
        assertEquals("3 (all paging is restricted except for specified PDU sessions)", sessions.child("restrictionType").value)
        assertEquals("5", sessions.child("unrestrictedPduSessions").value)
        val voice = nr("$service 28 03 04 0202").child("pagingRestriction")
        assertEquals("4 (all paging is restricted except for voice service and specified PDU sessions)", voice.child("restrictionType").value)
        assertEquals("1, 9", voice.child("unrestrictedPduSessions").value)
        assertEquals("0", value("$service 28 01 00", "pagingRestriction", "restrictionType"))
        // 5GS additional request result (§9.11.3.81): service accept 0x34, registration accept 0x35.
        assertEquals("0 (no additional information)", value("7e 00 4e 34 01 00", "additionalRequestResult"))
        assertEquals("1 (paging restriction is accepted)", value("7e 00 4e 34 01 01", "additionalRequestResult"))
        assertEquals("2 (paging restriction is rejected)", value("7e 00 4e 34 01 02", "additionalRequestResult"))
        assertEquals("3", value("7e 00 4e 34 01 03", "additionalRequestResult"))
        assertEquals("1 (paging restriction is accepted)", value("7e 00 42 01 01 35 01 01", "additionalRequestResult"))
        // Extended DRX (24.008 §10.5.5.32): NR and E-UTRA columns; on NR the window is octet 4's.
        assertEquals("NR 2.56 s, E-UTRA 5.12 s", value("$registration 6e 01 20", "requestedExtendedDrxParameters", "eDrxCycle"))
        assertEquals("E-UTRA 3.84 s", value("$registration 6e 01 20", "requestedExtendedDrxParameters", "pagingTimeWindow"))
        assertEquals("NR 13, E-UTRA 2621.44 s", value("$registration 6e 01 2d", "requestedExtendedDrxParameters", "eDrxCycle"))
        assertEquals("NR 40.96 s, E-UTRA 3.84 s", value("$registration 6e 02 20 1f", "requestedExtendedDrxParameters", "pagingTimeWindow"))
        assertEquals("NR 32, E-UTRA 3.84 s", value("$registration 6e 02 20 20", "requestedExtendedDrxParameters", "pagingTimeWindow"))
        // Network-initiated deregistration (§8.2.14): the cause is TV, the rejected NSSAI is 0x6D, 0x69 is not there.
        val deregistration = nr("7e 00 47 01  58 16  6d 02 1001  69 02 1001  3a 01 22")
        assertEquals("22 (congestion)", deregistration.child("mmCause").value)
        assertEquals("eMBB", deregistration.child("rejectedNssai").child("[0]").child("sNssai").value)
        assertEquals("1001", deregistration.child("element 0x69").value)
        assertEquals("2 h", deregistration.child("lowerBoundTimerValue").value)
        // CIoT small data container (§9.11.3.18B): DDX and PSI by data type.
        val data = nr("7e 00 4f 00 6f 03 0d aabb").child("ciotSmallDataContainer")
        assertEquals(listOf("dataType : control plane user data", "ddx : 1", "pduSessionIdentity : 5", "data : aabb"), data.children.map { "${it.name} : ${it.value}" })
        val sms = nr("7e 00 4f 00 6f 03 3f aabb").child("ciotSmallDataContainer")
        assertEquals(listOf("dataType : SMS", "data : aabb"), sms.children.map { "${it.name} : ${it.value}" })
        val location = nr("7e 00 4f 00 6f 06 57 02 c1c2 aabb").child("ciotSmallDataContainer")
        assertEquals(listOf("dataType : location services", "ddx : 2", "additionalInformation : c1c2", "data : aabb"), location.children.map { "${it.name} : ${it.value}" })
        assertEquals("05aabb", value("7e 00 4f 00 6f 04 40 05 aabb", "ciotSmallDataContainer", "data"))
        assertEquals(listOf("dataType : 7", "data : aa"), nr("7e 00 4f 00 6f 02 e0 aa").child("ciotSmallDataContainer").children.map { "${it.name} : ${it.value}" })
        // Rejected NSSAI cause 3 exists only in the extended list (§9.11.3.46, §9.11.3.75).
        assertEquals("3", value("7e 00 42 01 01 11 02 1301", "rejectedNssai", "[0]", "cause"))
        assertEquals("3 (S-NSSAI not available due to maximum number of UEs reached)", value("7e 00 42 01 01 68 03 00 1301", "extendedRejectedNssai", "[0]", "[0]", "cause"))
        // Number of elements 8–15 counts as 8; a reserved list type is not read.
        assertEquals(8, nr("7e 00 42 01 01 68 11 0f ${"1001".repeat(8)}").child("extendedRejectedNssai").child("[0]").children.size)
        assertEquals("201001", value("7e 00 42 01 01 68 03 20 1001", "extendedRejectedNssai"))
        // Service area list (§9.11.3.49): 16–31 elements count as 16.
        assertEquals("262-02 TAC 1..16", value("7e 00 42 01 01 27 07 3f 62f220 000001", "serviceAreaList", "[0]", "taiRange"))
        // SOR transparent container with additional parameters (§9.11.3.51): the list has a length octet.
        val zeros = "00".repeat(16)
        val listed = nr("7e 00 42 01 01 73 001b 16 $zeros 0001 05 62f220 4000 01aa").child("sorTransparentContainer")
        assertEquals("262-02 (E-UTRA)", listed.child("plmnList").child("[0]").value)
        assertEquals("01aa", listed.child("additionalParameters").value)
        val unlisted = nr("7e 00 42 01 01 73 0015 14 $zeros 0001 01aa").child("sorTransparentContainer")
        assertEquals("01aa", unlisted.child("additionalParameters").value)
        assertNull(unlisted.children.firstOrNull { it.name == "plmnList" || it.name == "securedPacket" })
        // An empty LADN indication asks for LADN information (§5.5.1.2.2).
        assertEquals("LADN information requested", value("$registration 74 0000", "ladnIndication"))
        // GPRS timer 2: units 3–6 count in minutes (24.008 §10.5.7.3).
        assertEquals("10 min", value("7e 00 44 16 5f 01 6a", "t3346Value"))
    }

    @Test
    fun eachMessageFramesItsOwnElements() {
        // 0x56 is TLV in a registration request (AUN3 indication), not the TV it is nowhere in 5GMM.
        val request = nr("$registration 56 01 01 18 01 01")
        assertEquals("01", request.child("element 0x56").value)
        assertEquals("data centric", request.child("ueUsageSetting").value)
        val result = nr("7e 00 5a 00 0004 03000004 55 22 ${"00".repeat(34)}")
        assertEquals("00".repeat(34), result.child("element 0x55").value)
        assertNull(result.children.firstOrNull { it.name == "informationElements" })
        assertEquals("00f110", value("7e 00 42 01 01 13 03 00f110", "element 0x13"))
        // Time zones are in a configuration update, as TV; a registration accept has none.
        assertEquals("40", value("7e 00 42 01 01 46 01 40", "element 0x46"))
        assertEquals(NasLte.timeZone("localTimeZone", bytes("40")).value, value("7e 00 54 46 40", "localTimeZone"))
        assertEquals("16", value("7e 00 4e 58 01 16", "element 0x58"))
        assertEquals("2 (rejection of paging)", value("7e 00 4f 00 29 01 02", "ueRequestType"))
        // RAND is TV only in the authentication request.
        assertEquals("aa", value("7e 00 57 21 01 aa", "element 0x21"))
        // A session message frames only its own TV elements: no RQ timer in a release request.
        assertEquals("aa", value("2e 01 01 d1 56 01 aa", "element 0x56"))
    }

    @Test
    fun multiplePayloadsCarryTlvOptions() {
        val down = nr("7e 00 68 0f 0012 01 000f 31 12 01 05 58 01 16 37 01 61 2e 05 00 d6 24").child("payloadContainer").child("[0]")
        assertEquals("1 (N1 SM information)", down.child("payloadContainerType").value)
        assertEquals("5", down.child("pduSessionIdentity").value)
        assertEquals("22 (congestion)", down.child("mmCause").value)
        assertEquals("2 s", down.child("backOffTimerValue").value)
        assertEquals("36 (regular deactivation)", down.child("payloadContainer").child("smCause").value)
        val up = nr("7e 00 67 0f 001a 01 0017 21 80 01 01 25 09 08 696e7465726e6574 2e 05 01 c1 ffff 91 a1").child("payloadContainer").child("[0]")
        assertEquals("1 (initial request)", up.child("requestType").value)
        assertEquals("internet", up.child("dnn").value)
        assertEquals("0xc1", up.child("payloadContainer").child("messageType").value)
        // An unknown option; an option that overruns its entry; an entry that overruns the container.
        val odd = nr("7e 00 68 0f 0016 03  0009 11 33 01 aa 2e 05 00 d6 24  0004 11 12 05 05  0010 01 2e").child("payloadContainer")
        assertEquals("aa", odd.child("[0]").child("element 0x33").value)
        assertEquals("36 (regular deactivation)", odd.child("[0]").child("payloadContainer").child("smCause").value)
        assertEquals(listOf("payloadContainerType", "informationElements"), odd.child("[1]").children.map { it.name })
        assertEquals("120505", odd.child("[1]").child("informationElements").value)
        assertEquals("0010012e", odd.child("informationElements").value)
    }

    @Test
    fun nestingStopsWhereTheSpecificationStops() {
        NestedNas.onSmallStack {
            for (message in listOf(NestedNas.payloads(2000), NestedNas.sessionTransports(2000), NestedNas.protectedNr(2000), NestedNas.containers(2000))) {
                NasNr.decode(message)!!
            }
        }
        // Multiple payloads in an entry, and a 5GMM message as N1 SM information, stay bytes.
        val payloads = NestedNas.payloads(2)
        assertEquals(AsnSchema.hex(payloads.copyOfRange(10, payloads.size)), nr(AsnSchema.hex(payloads)).child("payloadContainer").child("[0]").child("payloadContainer").value)
        val transports = NestedNas.sessionTransports(2)
        assertEquals(AsnSchema.hex(transports.copyOfRange(6, transports.size)), nr(AsnSchema.hex(transports)).child("payloadContainer").value)
        // A protected message holds a plain one only.
        assertEquals("0x68", nr(AsnSchema.hex(NestedNas.protectedNr(1))).child("message").child("messageType").value)
        val twice = NestedNas.protectedNr(2)
        assertEquals(AsnSchema.hex(twice.copyOfRange(7, twice.size)), nr(AsnSchema.hex(twice)).child("ciphered").value)
        // The message in a NAS message container has no container of its own.
        val containers = NestedNas.containers(2)
        val inner = nr(AsnSchema.hex(containers)).child("nasMessageContainer")
        assertEquals("1 (initial registration), follow-on request pending", inner.child("registrationType").value)
        assertEquals(AsnSchema.hex(containers.copyOfRange(20, containers.size)), inner.child("nasMessageContainer").value)
    }
}
