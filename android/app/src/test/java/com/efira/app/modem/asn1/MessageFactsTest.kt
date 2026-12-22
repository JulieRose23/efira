package com.efira.app.modem.asn1

import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Test

/** MessageFacts on made-up messages shaped like decoder output (modelled on Pixel 9 and X52 logs). */
class MessageFactsTest {
    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
    private fun node(name: String, vararg parts: AsnNode) = AsnNode(name, null, parts.toList())
    private fun list(name: String, vararg items: AsnNode) = AsnNode(name, null, items.mapIndexed { i, item -> AsnNode("[$i]", item.value, item.children) })
    private fun digits(name: String, text: String) = AsnNode(name, null, text.mapIndexed { i, c -> leaf("[$i]", c.toString()) })
    private fun bits(value: Long, length: Int) = "'" + java.lang.Long.toBinaryString(value).padStart(length, '0') + "'B"
    private fun fact(kind: FactKind, vararg args: String) = MessageFact(kind, *args)

    private fun hex(text: String) = text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun facts(layer: L3Layer, name: String, tree: AsnNode, sim: Int = 1, facts: MessageFacts = MessageFacts(), uplink: Boolean = false): List<MessageFact> =
        facts.of(L3Message(1, 0, sim, layer, uplink, "DL-DCCH", name, null, null, null, ByteArray(0))) { tree }

    @Test
    fun aCellsBroadcastSaysWhoItIsAndWhetherItShowsTheIcon() {
        val sib1 = node(
            "BCCH-DL-SCH-Message",
            node(
                "systemInformationBlockType1",
                node(
                    "cellAccessRelatedInfo",
                    list("plmn-IdentityList", node("x", node("plmn-Identity", digits("mcc", "262"), digits("mnc", "01")), leaf("cellReservedForOperatorUse", "notReserved"))),
                    leaf("trackingAreaCode", bits(1498, 16)),
                    leaf("cellIdentity", bits(105005L * 256 + 208, 28)),
                    leaf("cellBarred", "notBarred"),
                ),
                leaf("freqBandIndicator", "3"),
            ),
        )
        val shared = MessageFacts()
        assertEquals(listOf(fact(FactKind.CELL, "262-01 · B3 · eNB 105005/208 · TAC 1498")), facts(L3Layer.LTE_RRC, "System Information Block Type 1", sib1, facts = shared))
        // SIB2 as a Pixel logged it: upperLayerIndication (the 5G icon), and barring info that bars nothing.
        val sib2 = node(
            "BCCH-DL-SCH-Message",
            list("sib-TypeAndInfo", node("x", node("sib2", node("ac-BarringInfo", leaf("ac-BarringForEmergency", "false")), list("plmn-InfoList-r15", node("x", leaf("upperLayerIndication-r15", "true")))))),
        )
        assertEquals(listOf(fact(FactKind.ICON_5G)), facts(L3Layer.LTE_RRC, "System Information", sib2, facts = shared))
        val barred = node(
            "BCCH-DL-SCH-Message",
            list(
                "sib-TypeAndInfo",
                node("x", node("sib2", node("ac-BarringInfo", leaf("ac-BarringForEmergency", "false"), node("ac-BarringForMO-Data", leaf("ac-BarringFactor", "p50"), leaf("ac-BarringTime", "s16"))))),
                node("x", node("sib5", list("interFreqCarrierFreqList", node("x", leaf("dl-CarrierFreq", "6400"), leaf("cellReselectionPriority", "3")), node("x", leaf("dl-CarrierFreq", "3050"), leaf("cellReselectionPriority", "6"))))),
            ),
        )
        assertEquals(listOf(fact(FactKind.BARRING_DATA, "50"), fact(FactKind.LTE_CARRIERS, "B7 › B20")), facts(L3Layer.LTE_RRC, "System Information", barred))
    }

    @Test
    fun aReconfigurationSaysWhatChanges() {
        val sync = node(
            "reconfigurationWithSync",
            node(
                "spCellConfigCommon", leaf("physCellId", "748"),
                node(
                    "downlinkConfigCommon",
                    node("frequencyInfoDL", leaf("absoluteFrequencySSB", "641760"), list("frequencyBandList", leaf("x", "78")), list("scs-SpecificCarrierList", node("x", leaf("subcarrierSpacing", "kHz30"), leaf("carrierBandwidth", "245")))),
                ),
            ),
        )
        val tree = node(
            "DL-DCCH-Message",
            node("mobilityControlInfo", leaf("targetPhysCellId", "245"), node("carrierFreq", leaf("dl-CarrierFreq", "3050"))),
            list("sCellToReleaseList-r10", leaf("x", "3")),
            list("sCellToAddModList-r10", node("x", leaf("sCellIndex-r10", "2"), node("cellIdentification-r10", leaf("physCellId-r10", "55"), leaf("dl-CarrierFreq-r10", "6400")))),
            node("nr-Config-r15", node("setup", node("nr-SecondaryCellGroupConfig-r15", node("rrcReconfiguration", node("secondaryCellGroup", node("spCellConfig", sync)))))),
        )
        assertEquals(
            listOf(fact(FactKind.HANDOVER, "B7 · PCI 245"), fact(FactKind.NR_CELL, "n78 · PCI 748 · 90 MHz"), fact(FactKind.CA_RELEASED, "−1"), fact(FactKind.CA, "+B20")),
            facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", tree),
        )
        assertEquals(listOf(fact(FactKind.NR_OFF)), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("DL-DCCH-Message", node("nr-Config-r15", node("release")))))
        // A sync without its common config (Need M) keeps the cell of the SIM's last sync.
        val same = MessageFacts()
        facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", tree, facts = same)
        val resync = node("DL-DCCH-Message", node("nr-Config-r15", node("setup", node("secondaryCellGroup", node("spCellConfig", node("reconfigurationWithSync", leaf("newUE-Identity", "29227")))))))
        assertEquals(listOf(fact(FactKind.NR_CELL, "n78 · PCI 748 · 90 MHz")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", resync, facts = same))
        // A new connection forgets it: SA's RRC Setup names no cell, which may differ from the last sync's.
        facts(L3Layer.NR_RRC, "RRC Setup Request", node("UL-CCCH-Message"), facts = same)
        assertEquals(listOf(fact(FactKind.NR_CELL, "NR")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", resync, facts = same))
        // The network measures NR with event B1, looking for a 5G cell to add.
        val measuring = node(
            "DL-DCCH-Message",
            node(
                "measConfig",
                list("measObjectToAddModList", node("x", leaf("measObjectId", "4"), node("measObject", node("measObjectNR-r15", leaf("carrierFreq-r15", "643334"))))),
                list("reportConfigToAddModList", node("x", node("reportConfig", node("reportConfigInterRAT", node("triggerType", node("event", node("eventId", node("eventB1-NR-r15")))))))),
            ),
        )
        assertEquals(listOf(fact(FactKind.LOOK_FOR_NR, "n77/78")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", measuring))
    }

    /** The cells of each fact as [NamedCell] writes them, with their names in its text. */
    private fun cells(facts: List<MessageFact>): List<String> = facts.flatMap { it.cells }.map { listOfNotNull(it.toString(), it.named).joinToString(" ") }

    @Test
    fun aFactKnowsTheCellsItIsAbout() {
        val sync = node(
            "reconfigurationWithSync",
            node(
                "spCellConfigCommon", leaf("physCellId", "748"),
                node("downlinkConfigCommon", node("frequencyInfoDL", leaf("absoluteFrequencySSB", "641760"), list("frequencyBandList", leaf("x", "78")))),
            ),
        )
        val added = node(
            "x", leaf("sCellIndex-r10", "2"), node("cellIdentification-r10", leaf("physCellId-r10", "55"), leaf("dl-CarrierFreq-r10", "65535")), leaf("dl-CarrierFreq-v1090", "66786"),
        )
        val tree = node(
            "DL-DCCH-Message",
            node("mobilityControlInfo", leaf("targetPhysCellId", "245"), node("carrierFreq", leaf("dl-CarrierFreq", "3050"))),
            list("sCellToAddModList-r10", added),
            node("nr-Config-r15", node("setup", node("nr-SecondaryCellGroupConfig-r15", node("rrcReconfiguration", node("secondaryCellGroup", node("spCellConfig", sync)))))),
        )
        val sim = MessageFacts()
        val changed = facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", tree, facts = sim)
        assertEquals(listOf("LTE(3050/245) PCI 245", "NR(641760/748) PCI 748", "LTE(66786/55) PCI 55"), cells(changed))
        assertEquals("the band of a 5G cell as the message has it", 78, changed.first { it.kind == FactKind.NR_CELL }.cells.single().band)
        // An EARFCN over 65535 has a field of its own.
        val far = node("DL-DCCH-Message", node("mobilityControlInfo", leaf("targetPhysCellId", "7"), node("carrierFreq", leaf("dl-CarrierFreq", "65535")), node("carrierFreq-v9e0", leaf("dl-CarrierFreq-v9e0", "66786"))))
        val handover = facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", far).single()
        assertEquals("B66 · PCI 7", handover.args.single())
        assertEquals(listOf("LTE(66786/7) PCI 7"), cells(listOf(handover)))
        // A sync that does not name the cell again: the one of the last.
        val resync = node("DL-DCCH-Message", node("nr-Config-r15", node("setup", node("secondaryCellGroup", node("spCellConfig", node("reconfigurationWithSync", leaf("newUE-Identity", "29227")))))))
        assertEquals(listOf("NR(641760/748) PCI 748"), cells(facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", resync, facts = sim)))

        // A report has its neighbours' channel from what it was told to measure, and all of them, though it writes two.
        fun measured(id: Int, kind: String, field: String, channel: Int) = node("x", leaf("measObjectId", "$id"), node("measObject", node(kind, leaf(field, "$channel"))))
        val config = node(
            "DL-DCCH-Message",
            node(
                "rrcConnectionReconfiguration-r8",
                node(
                    "measConfig",
                    list("measObjectToAddModList", measured(1, "measObjectEUTRA", "carrierFreq", 1300), measured(2, "measObjectNR-r15", "carrierFreq-r15", 372750)),
                    list("reportConfigToAddModList", node("x", leaf("reportConfigId", "1"), node("reportConfig", node("triggerType", node("event", node("eventId", node("eventA3"))))))),
                    list(
                        "measIdToAddModList",
                        node("x", leaf("measId", "1"), leaf("measObjectId", "1"), leaf("reportConfigId", "1")), node("x", leaf("measId", "2"), leaf("measObjectId", "2"), leaf("reportConfigId", "1")),
                    ),
                ),
            ),
        )
        facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", config, facts = sim)
        fun report(id: Int, list: AsnNode) = facts(
            L3Layer.LTE_RRC, "Measurement Report",
            node("UL-DCCH-Message", node("measResults", leaf("measId", "$id"), node("measResultPCell", leaf("rsrpResult", "40")), node("measResultNeighCells", list))), facts = sim, uplink = true,
        )
        fun lte(pci: Int, rsrp: Int) = node("x", leaf("physCellId", "$pci"), node("measResult", leaf("rsrpResult", "$rsrp")))
        val heard = report(1, list("measResultListEUTRA", lte(42, 46), lte(429, 40), lte(7, 30)))
        assertEquals("B3 · PCI 42 −95 dBm, PCI 429 −101 dBm +1", heard.single().args[0])
        assertEquals(listOf("LTE(1300/42 -95) PCI 42", "LTE(1300/429 -101) PCI 429", "LTE(1300/7 -111) PCI 7"), cells(heard))
        val nr = list("measResultNeighCellListNR-r15", node("x", leaf("pci-r15", "214"), node("measResultCell-r15", leaf("rsrpResult-r15", "50"))))
        assertEquals(listOf("NR(372750/214 -107) PCI 214"), cells(report(2, nr)))
        // Without its configuration, which carrier it measured is not known.
        assertEquals(listOf("LTE(-1/42 -95) PCI 42"), cells(report(9, list("measResultListEUTRA", lte(42, 46)))))
        // A cell whose identity the phone has read for the network.
        val global = node("cellGlobalId", node("plmn-Identity", digits("mcc", "262"), digits("mnc", "02")), leaf("cellIdentity", bits(40374L * 256 + 21, 28)))
        val told = report(1, list("measResultListEUTRA", node("x", leaf("physCellId", "324"), node("cgi-Info", global), node("measResult"))))
        assertEquals("PCI 324 = eNB 40374/21", told.single().args.single())
        assertEquals(listOf("LTE(-1/324 id ${40374L * 256 + 21})"), cells(told))
        assertEquals(262_002, told.single().cells.single().network)

        // 2G and 3G: a BSIC as one number, and scrambling codes on the message's own channel.
        val older = facts(L3Layer.GSM_RR, "Handover Command", node("RR", node("cellDescription", leaf("ncc", "3"), leaf("bcc", "5"), leaf("bcchArfcn", "62"))))
        assertEquals(listOf("GSM(62/29) BSIC 35"), cells(older))
        val active = node(
            "DL-DCCH-Message", list("rl-AdditionInformationList", node("x", leaf("primaryScramblingCode", "210"))), list("rl-RemovalInformationList", node("x", leaf("primaryScramblingCode", "21"))),
        )
        val soft = MessageFacts().of(L3Message(1, 0, 1, L3Layer.UMTS_RRC, false, "DL-DCCH", "Active Set Update", null, 5, 10663, ByteArray(0))) { active }
        assertEquals(listOf("WCDMA(10663/210) PSC 210", "WCDMA(10663/21) PSC 21"), cells(soft))
    }

    @Test
    fun aReleaseSaysWhereThePhoneGoesNext() {
        val tree = node(
            "DL-DCCH-Message",
            node(
                "rrcConnectionRelease-r8", leaf("releaseCause", "other"),
                node("redirectedCarrierInfo", leaf("utra-FDD", "10737")),
                node(
                    "idleModeMobilityControlInfo",
                    list(
                        "freqPriorityListEUTRA",
                        node("x", leaf("carrierFreq", "3350"), leaf("cellReselectionPriority", "7")),
                        node("x", leaf("carrierFreq", "250"), leaf("cellReselectionPriority", "4")),
                        node("x", leaf("carrierFreq", "1600"), leaf("cellReselectionPriority", "5")),
                        node("x", leaf("carrierFreq", "3500"), leaf("cellReselectionPriority", "4")),
                    ),
                ),
            ),
        )
        assertEquals(listOf(fact(FactKind.REDIRECT, "3G B1 · 10737"), fact(FactKind.PRIORITIES, "B7 › B3 › B1/B8")), facts(L3Layer.LTE_RRC, "RRC Connection Release", tree))
    }

    @Test
    fun securityCausesAndFailuresInWords() {
        val none = node("DL-DCCH-Message", node("securityAlgorithmConfig", leaf("cipheringAlgorithm", "eea0"), leaf("integrityProtAlgorithm", "eia2")))
        assertEquals(listOf(fact(FactKind.NO_CIPHERING, "RRC")), facts(L3Layer.LTE_RRC, "Security Mode Command", none))
        val aes = node("DL-DCCH-Message", node("securityAlgorithmConfig", leaf("cipheringAlgorithm", "nea2"), leaf("integrityProtAlgorithm", "nia0")))
        assertEquals(listOf(fact(FactKind.CIPHERING, "RRC", "AES"), fact(FactKind.NO_INTEGRITY, "RRC")), facts(L3Layer.NR_RRC, "Security Mode Command", aes))
        // NAS's own command names its layer, apart from RRC's with the same algorithm.
        val nas = node("EMM", node("selectedNasSecurityAlgorithms", leaf("ciphering", "EEA2"), leaf("integrity", "EIA0")))
        assertEquals(listOf(fact(FactKind.CIPHERING, "NAS", "AES"), fact(FactKind.NO_INTEGRITY, "NAS")), facts(L3Layer.LTE_EMM, "Security Mode Command", nas))
        assertEquals(listOf(fact(FactKind.CAUSE_ANSWER)), facts(L3Layer.LTE_RRC, "RRC Connection Request", node("UL-CCCH-Message", leaf("establishmentCause", "mt-Access"))))
        assertEquals(listOf(fact(FactKind.CAUSE_VOICE)), facts(L3Layer.LTE_RRC, "RRC Connection Request", node("UL-CCCH-Message", leaf("establishmentCause", "mo-VoiceCall-v1280"))))
        assertEquals(listOf(fact(FactKind.NR_LOST_SIGNAL)), facts(L3Layer.LTE_RRC, "SCG Failure Information NR", node("UL-DCCH-Message", leaf("failureType-r15", "t310-Expiry"))))
        assertEquals(listOf(fact(FactKind.DROP_HANDOVER)), facts(L3Layer.LTE_RRC, "RRC Connection Reestablishment Request", node("UL-CCCH-Message", leaf("reestablishmentCause", "handoverFailure"))))
        assertEquals(listOf(fact(FactKind.REJECTED_WAIT, "10")), facts(L3Layer.LTE_RRC, "RRC Connection Reject", node("DL-CCCH-Message", leaf("waitTime", "10"))))
    }

    @Test
    fun nasSaysVoiceDataAndNetwork() {
        // An attach accept with IMS voice over PS supported (EPS network feature support, 0x64) and its default bearer
        // inside: APN "ims", IPv6 only although both families were requested (cause 51).
        val hex = "07 42 02 49 06 00 52f530 1234 00 16 52 01 c1 01 09 04 03696d73 09 02 0000000000000001 58 33 64 01 01".replace(" ", "")
        val pdu = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val message = L3.lteNasMessage(1, 0, 1, pdu, false, esm = false)!!
        assertEquals(
            listOf(fact(FactKind.VOLTE), fact(FactKind.NO_EMERGENCY_IMS), fact(FactKind.APN, "ims · IPv6"), fact(FactKind.IPV6_ONLY), fact(FactKind.PERIODIC_UPDATE, "54")),
            MessageFacts().of(message) { Nas.lte(it.pdu, it.uplink) },
        )
        // CS domain requested and refused (SMS only), and the equivalent PLMNs.
        val combined = node(
            "EMM", leaf("emmCause", "18 (CS domain not available)"), leaf("additionalUpdateResult", "2"),
            node("epsNetworkFeatureSupport", leaf("imsVoiceOverPs", "not supported")), list("equivalentPlmns", leaf("x", "255-01"), leaf("x", "255-03")),
        )
        assertEquals(
            listOf(fact(FactKind.NO_VOLTE), fact(FactKind.CS_REFUSED, "CS domain not available"), fact(FactKind.SMS_ONLY), fact(FactKind.EQUIVALENT_NETWORKS, "255-01, 255-03")),
            facts(L3Layer.LTE_EMM, "Tracking Area Update Accept", combined),
        )
        assertEquals(
            listOf(fact(FactKind.NETWORK_NAME, "Telekom.de"), fact(FactKind.NETWORK_TIME, "2026-11-21 09:51:36 UTC+1")),
            facts(L3Layer.LTE_EMM, "EMM Information", node("EMM", leaf("fullNameForNetwork", "Telekom.de"), leaf("universalTimeAndLocalTimeZone", "2026-11-21 09:51:36 UTC+1"))),
        )
        // A PDN request, the APN once the connection is ciphered, and a later AMBR change (data allowance used up).
        assertEquals(
            listOf(fact(FactKind.SESSION_REQUEST, "ims · IPv4v6")),
            facts(L3Layer.LTE_ESM, "PDN Connectivity Request", node("ESM", leaf("requestType", "1 (initial request)"), leaf("pdnType", "3 (IPv4v6)"), leaf("accessPointName", "ims")), uplink = true),
        )
        assertEquals(listOf(fact(FactKind.APN, "internet.v6.telekom")), facts(L3Layer.LTE_ESM, "ESM Information Response", node("ESM", leaf("accessPointName", "internet.v6.telekom")), uplink = true))
        assertEquals(
            listOf(fact(FactKind.AMBR, "384 Kbps", "384 Kbps")),
            facts(L3Layer.LTE_ESM, "Modify EPS Bearer Context Request", node("ESM", node("apnAmbr", leaf("downlink", "384 Kbps"), leaf("uplink", "384 Kbps")))),
        )
        val bearer = node(
            "ESM", leaf("messageType", "0xc1"), node("epsQos", leaf("qci", "9")), leaf("accessPointName", "internet.mnc007.mcc262.gprs"),
            node("pdnAddress", leaf("type", "IPv4v6")), node("apnAmbr", leaf("downlink", "50 Mbps"), leaf("uplink", "32 Mbps")),
        )
        assertEquals(listOf(fact(FactKind.APN, "internet · IPv4v6"), fact(FactKind.AMBR, "50 Mbps", "32 Mbps")), facts(L3Layer.LTE_ESM, "Activate Default EPS Bearer Context Request", bearer))
        // Only the extended APN-AMBR, above the APN-AMBR's range.
        val wide = node("ESM", leaf("accessPointName", "internet"), node("extendedApnAmbr", leaf("downlink", "4.295 Tbps"), leaf("uplink", "4.295 Tbps")))
        assertEquals(listOf(fact(FactKind.APN, "internet"), fact(FactKind.AMBR, "4.295 Tbps", "4.295 Tbps")), facts(L3Layer.LTE_ESM, "Activate Default EPS Bearer Context Request", wide))
        assertEquals(listOf(fact(FactKind.VOICE_BEARER)), facts(L3Layer.LTE_ESM, "Activate Dedicated EPS Bearer Context Request", node("ESM", node("epsQos", leaf("qci", "1")))))
        val ims = node("ESM", node("epsQos", leaf("qci", "5")), leaf("accessPointName", "ims.mnc001.mcc262.gprs"), node("pdnAddress", leaf("type", "IPv6")))
        assertEquals(listOf(fact(FactKind.APN, "ims · IPv6"), fact(FactKind.IMS_BEARER)), facts(L3Layer.LTE_ESM, "Activate Default EPS Bearer Context Request", ims))
        assertEquals(listOf(fact(FactKind.NETWORK_NAME, "o2 - de")), facts(L3Layer.LTE_EMM, "EMM Information", node("EMM", leaf("fullNameForNetwork", "o2 - de"))))
    }

    @Test
    fun lteNasSaysWhyItWasRefusedAndHowThePhoneLeaves() {
        // As a Pixel logged them (Telekom.de, vodafone.de): the cause comes from the message itself.
        fun emm(hex: String, uplink: Boolean): List<MessageFact> {
            val clean = hex.replace(" ", "")
            val pdu = ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            val message = L3.lteNasMessage(1, 0, 1, pdu, uplink, esm = false)!!
            return MessageFacts().of(message) { Nas.lte(it.pdu, it.uplink) }
        }
        assertEquals(listOf(fact(FactKind.REJECTED_BECAUSE, "EPS services not allowed in this PLMN")), emm("07 44 0e", uplink = false))
        assertEquals(listOf(fact(FactKind.REJECTED_BECAUSE, "UE identity cannot be derived by the network")), emm("07 4b 09", uplink = false))
        assertEquals(listOf(fact(FactKind.AUTH_REJECTED)), emm("07 54", uplink = false))
        assertEquals(listOf(fact(FactKind.AUTH_FAILED, "synch failure")), emm("07 5c 15 30 0e 0102030405060708090a0b0c0d0e", uplink = true))
        // A UE detach with the switch-off bit, by GUTI; network-ordered ones with and without re-attach required.
        assertEquals(listOf(fact(FactKind.SWITCH_OFF)), emm("07 45 1b 0b f6 62f220 ea61 20 c602f1c7", uplink = true))
        assertEquals(listOf(fact(FactKind.DEREGISTER)), emm("07 45 11 0b f6 62f220 ea61 20 c602f1c7", uplink = true))
        assertEquals(listOf(fact(FactKind.REREGISTER)), emm("07 45 01", uplink = false))
        assertEquals(listOf(fact(FactKind.DEREGISTERED_BECAUSE, "implicitly detached")), emm("07 45 02 53 0a", uplink = false))
        assertEquals(listOf(fact(FactKind.IMEI_ASKED)), emm("07 55 03", uplink = false))
        assertEquals(listOf(fact(FactKind.IMSI_ASKED)), emm("07 55 01", uplink = false))
        // An attach with the IMSI itself (no GUTI yet) goes unprotected.
        val request = node("EMM", leaf("messageType", "0x41"), leaf("epsAttachType", "2 (combined EPS/IMSI attach)"), node("epsMobileIdentity", leaf("type", "IMSI"), leaf("digits", "262010000000001")))
        assertEquals(listOf(fact(FactKind.REGISTRATION), fact(FactKind.IMSI_SENT)), facts(L3Layer.LTE_EMM, "Attach Request", request, uplink = true))
        val known = node("EMM", leaf("epsAttachType", "1 (EPS attach)"), node("epsMobileIdentity", leaf("type", "GUTI")))
        assertEquals(listOf(fact(FactKind.REGISTRATION)), facts(L3Layer.LTE_EMM, "Attach Request", known, uplink = true))
        // The UE's usage setting at registration and its voice domain preference.
        val centric = node(
            "EMM", leaf("epsAttachType", "1 (EPS attach)"), node("epsMobileIdentity", leaf("type", "GUTI")),
            node("voiceDomainPreference", leaf("ueUsageSetting", "voice centric"), leaf("voiceDomainPreference", "IMS PS voice preferred")),
        )
        assertEquals(
            listOf(fact(FactKind.REGISTRATION), fact(FactKind.USAGE_VOICE), fact(FactKind.VOICE_IMS_PREFERRED)),
            facts(L3Layer.LTE_EMM, "Attach Request", centric, uplink = true),
        )
        val moved = node("EMM", leaf("epsUpdateType", "0 (TA updating)"), node("voiceDomainPreference", leaf("ueUsageSetting", "data centric"), leaf("voiceDomainPreference", "CS voice preferred")))
        assertEquals(
            listOf(fact(FactKind.TAU_NEW_AREA), fact(FactKind.USAGE_DATA), fact(FactKind.VOICE_CS_PREFERRED)),
            facts(L3Layer.LTE_EMM, "Tracking Area Update Request", moved, uplink = true),
        )
        // What an accept adds: emergency calls over IMS here, extra emergency numbers (two BCD digits per octet, low
        // digit first, as the decoder lays them out), and the periodic update timer.
        val numbers = NasLte.emergencyNumbers("emergencyNumberList", "030111f0030211f2".chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        assertEquals(listOf("110 (police)", "112 (ambulance)"), numbers.children.map { it.value })
        val accepted = node(
            "EMM", node("epsNetworkFeatureSupport", leaf("imsVoiceOverPs", "supported"), leaf("emergencyBearerServices", "not supported")),
            numbers, leaf("t3412Value", "54 min"),
        )
        assertEquals(
            listOf(fact(FactKind.VOLTE), fact(FactKind.NO_EMERGENCY_IMS), fact(FactKind.EMERGENCY_NUMBERS, "110, 112"), fact(FactKind.PERIODIC_UPDATE, "54")),
            facts(L3Layer.LTE_EMM, "Attach Accept", accepted),
        )
        assertEquals(listOf(fact(FactKind.PERIODIC_UPDATE_HOURS, "3")), facts(L3Layer.LTE_EMM, "Tracking Area Update Accept", node("EMM", leaf("t3412Value", "3 h"))))
        // The extended value takes the place of the plain one beside it.
        val extended = node("EMM", leaf("t3412Value", "54 min"), leaf("t3412ExtendedValue", "1 h"))
        assertEquals(listOf(fact(FactKind.PERIODIC_UPDATE_HOURS, "1")), facts(L3Layer.LTE_EMM, "Tracking Area Update Accept", extended))
        // Causes every NAS protocol shares have words too.
        assertEquals(listOf(fact(FactKind.REJECTED_BECAUSE, "protocol error, unspecified")), emm("07 4e 6f", uplink = false))
        assertEquals(listOf(fact(FactKind.VOICE_BEARER)), facts(L3Layer.LTE_ESM, "Modify EPS Bearer Context Request", node("ESM", node("newEpsQos", leaf("qci", "1")))))
        // Bearer data: integrity protection when on, ciphering when off.
        val guarded = node(
            "RadioBearerConfig",
            list("drb-ToAddModList", node("x", node("pdcp-Config", node("drb", leaf("integrityProtection", "enabled")))), node("x", node("pdcp-Config", leaf("cipheringDisabled", "true")))),
        )
        assertEquals(listOf(fact(FactKind.USER_INTEGRITY), fact(FactKind.USER_NO_CIPHERING)), facts(L3Layer.NR_RRC, "Radio Bearer Config (PDU)", guarded))
        // "ESM failure" points at the ESM message inside, whose cause is the reason.
        val failed = node("EMM", leaf("emmCause", "19 (ESM failure)"), node("esmMessageContainer", leaf("esmCause", "27 (missing or unknown APN)")))
        assertEquals(listOf(fact(FactKind.REJECTED_BECAUSE, "missing or unknown APN")), facts(L3Layer.LTE_EMM, "Attach Reject", failed))
        assertEquals(
            listOf(fact(FactKind.BEARER_RELEASED, "regular deactivation")),
            facts(L3Layer.LTE_ESM, "Deactivate EPS Bearer Context Request", node("ESM", leaf("esmCause", "36 (regular deactivation)"))),
        )
        assertEquals(listOf(fact(FactKind.SESSION_CLOSING)), facts(L3Layer.LTE_ESM, "PDN Disconnect Request", node("ESM"), uplink = true))
        assertEquals(
            listOf(fact(FactKind.REJECTED_BECAUSE, "missing or unknown APN")),
            facts(L3Layer.LTE_ESM, "PDN Connectivity Reject", node("ESM", leaf("esmCause", "27 (missing or unknown APN)"))),
        )
    }

    @Test
    fun measurementsAsTheEventsTheyReport() {
        val sim = MessageFacts()
        fun measObject(id: Int, kind: String, field: String, channel: Int) = node("x", leaf("measObjectId", "$id"), node("measObject", node(kind, leaf(field, "$channel"))))
        fun report(id: Int, event: String, vararg condition: AsnNode) = node("x", leaf("reportConfigId", "$id"), node("reportConfig", node("reportConfigEUTRA", node("triggerType", node("event", node("eventId", node(event, *condition)))))))
        fun rsrp(name: String, code: Int) = node(name, leaf("threshold-RSRP", "$code"))
        fun measId(id: Int, measObject: Int, report: Int) = node("x", leaf("measId", "$id"), leaf("measObjectId", "$measObject"), leaf("reportConfigId", "$report"))
        fun lte(vararg parts: AsnNode) = node("DL-DCCH-Message", node("rrcConnectionReconfiguration-r8", *parts))
        // The network's measurement config: A2 and A3 on the serving carrier (B3), A5 towards B7, gaps to measure B7.
        val config = lte(
            node(
                "measConfig",
                list("measObjectToAddModList", measObject(1, "measObjectEUTRA", "carrierFreq", 1300), measObject(2, "measObjectEUTRA", "carrierFreq", 2850)),
                list(
                    "reportConfigToAddModList", report(1, "eventA3", leaf("a3-Offset", "4")), report(2, "eventA5", rsrp("a5-Threshold1", 30), rsrp("a5-Threshold2", 35)),
                    report(4, "eventA2", rsrp("a2-Threshold", 30)),
                ),
                list("measIdToAddModList", measId(1, 1, 1), measId(2, 2, 2), measId(4, 1, 4)),
                node("measGapConfig", node("setup", node("gapOffset", leaf("gp0", "12")))),
            ),
        )
        assertEquals(
            listOf(fact(FactKind.MEASURES, "A2 B3 < −110 dBm · A3 B3 +2 dB · A5 B7 < −110, > −105 dBm"), fact(FactKind.GAPS_ON, "40")),
            facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", config, facts = sim),
        )
        fun results(id: Int, level: Int, quality: Int?, vararg cells: Pair<Int, Int>) = node(
            "UL-DCCH-Message",
            node(
                "measResults", leaf("measId", "$id"),
                node("measResultPCell", *listOfNotNull(leaf("rsrpResult", "$level"), quality?.let { leaf("rsrqResult", "$it") }).toTypedArray()),
                *(if (cells.isEmpty()) emptyArray() else arrayOf(node("measResultNeighCells", list("measResultListEUTRA", *cells.map { (pci, rsrp) -> node("x", leaf("physCellId", "$pci"), node("measResult", leaf("rsrpResult", "$rsrp"))) }.toTypedArray())))),
            ),
        )
        // Each report as its measurement's event: RSRP 40 is −101 dBm, RSRQ 10 is −15 dB.
        assertEquals(listOf(fact(FactKind.MEAS_A3, "B3 · PCI 245 −95 dBm", "−101 dBm")), facts(L3Layer.LTE_RRC, "Measurement Report", results(1, 40, null, 245 to 46), facts = sim, uplink = true))
        assertEquals(listOf(fact(FactKind.MEAS_A2, "−110 dBm", "B3 · −112 dBm · −15 dB")), facts(L3Layer.LTE_RRC, "Measurement Report", results(4, 29, 10), facts = sim, uplink = true))
        assertEquals(
            listOf(fact(FactKind.MEAS_A5, "B7 · PCI 77 −99 dBm, PCI 78 −104 dBm +1", "−118 dBm")),
            facts(L3Layer.LTE_RRC, "Measurement Report", results(2, 23, null, 77 to 42, 78 to 37, 79 to 30), facts = sim, uplink = true),
        )
        // A measurement no logged reconfiguration set up: levels only.
        assertEquals(listOf(fact(FactKind.MEAS, "−101 dBm · PCI 7 −99 dBm")), facts(L3Layer.LTE_RRC, "Measurement Report", results(9, 40, null, 7 to 42), facts = sim, uplink = true))
        // A periodic report has no event: the strongest cells on its carrier.
        val periodic = lte(
            node(
                "measConfig",
                list("reportConfigToAddModList", node("x", leaf("reportConfigId", "5"), node("reportConfig", node("reportConfigEUTRA", node("triggerType", node("periodical", leaf("purpose", "reportStrongestCells"))))))),
                list("measIdToAddModList", measId(5, 2, 5)),
            ),
        )
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", periodic, facts = sim))
        assertEquals(listOf(fact(FactKind.MEAS_STRONGEST, "B7 · PCI 77 −99 dBm")), facts(L3Layer.LTE_RRC, "Measurement Report", results(5, 40, null, 77 to 42), facts = sim, uplink = true))
        // Gaps released once are reported; a repeated release, or a repeated identical measurement, adds nothing.
        val release = lte(node("measConfig", node("measGapConfig", node("release"))))
        assertEquals(listOf(fact(FactKind.GAPS_OFF)), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", release, facts = sim))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", release, facts = sim))
        // A removed measurement is named as configured and then forgotten, as is everything after a new connection.
        fun removal(vararg parts: AsnNode) = facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", lte(node("measConfig", *parts)), facts = sim)
        assertEquals(listOf(fact(FactKind.MEASURES_OFF, "A3 B3")), removal(list("measIdToRemoveList", leaf("x", "1"))))
        assertEquals(listOf(fact(FactKind.MEAS, "−101 dBm · PCI 245 −95 dBm")), facts(L3Layer.LTE_RRC, "Measurement Report", results(1, 40, null, 245 to 46), facts = sim, uplink = true))
        // Removing and re-adding in one message is not a stop; removing an object removes its measurements (the
        // periodic one is unnamed); a removal the log never saw set up is reported without a name.
        assertEquals(listOf(fact(FactKind.MEASURES, "A2 B3 < −110 dBm")), removal(list("measIdToRemoveList", leaf("x", "4")), list("measIdToAddModList", measId(4, 1, 4))))
        assertEquals(listOf(fact(FactKind.MEASURES_OFF, "A5 B7")), removal(list("measObjectToRemoveList", leaf("x", "2"))))
        assertEquals(listOf(fact(FactKind.MEASURES_OFF_ANY)), removal(list("measIdToRemoveList", leaf("x", "9"))))
        facts(L3Layer.LTE_RRC, "RRC Connection Request", node("UL-CCCH-Message", leaf("establishmentCause", "mo-Data")), facts = sim, uplink = true)
        assertEquals(listOf(fact(FactKind.MEAS, "−112 dBm · −15 dB")), facts(L3Layer.LTE_RRC, "Measurement Report", results(4, 29, 10), facts = sim, uplink = true))

        // The EN-DC NR leg: its measurements come inside LTE's reconfiguration, its reports inside LTE's transfer.
        val leg = MessageFacts()
        val nrConfig = node(
            "DL-DCCH-Message",
            node(
                "nr-SecondaryCellGroupConfig-r15",
                node(
                    "measConfig",
                    list("measObjectToAddModList", node("x", leaf("measObjectId", "1"), node("measObject", node("measObjectNR", leaf("ssbFrequency", "431070"), leaf("freqBandIndicatorNR", "1"))))),
                    list("reportConfigToAddModList", node("x", leaf("reportConfigId", "1"), node("reportConfig", node("reportConfigNR", node("reportType", node("eventTriggered", node("eventId", node("eventA3")))))))),
                    list("measIdToAddModList", measId(1, 1, 1)),
                ),
            ),
        )
        assertEquals(listOf(fact(FactKind.MEASURES, "A3 n1")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", nrConfig, facts = leg))
        fun nrCell(pci: Int, rsrp: Int) = arrayOf(leaf("physCellId", "$pci"), node("measResult", node("cellResults", node("resultsSSB-Cell", leaf("rsrp", "$rsrp")))))
        val nrResults = node(
            "measResults", leaf("measId", "1"),
            list("measResultServingMOList", node("x", leaf("servCellId", "1"), node("measResultServingCell", *nrCell(85, 60)))),
            node("measResultNeighCells", list("measResultListNR", node("x", *nrCell(235, 55)))),
        )
        assertEquals(
            listOf(fact(FactKind.MEAS_A3, "n1 · PCI 235 −102 dBm", "−97 dBm")),
            facts(L3Layer.LTE_RRC, "UL Information Transfer MRDC", node("UL-DCCH-Message", node("ul-DCCH-MessageNR-r15", nrResults)), facts = leg, uplink = true),
        )
        // Releasing the leg removes its measurements.
        facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("DL-DCCH-Message", node("nr-Config-r15", node("release"))), facts = leg)
        assertEquals(
            listOf(fact(FactKind.MEAS, "−97 dBm · PCI 235 −102 dBm")),
            facts(L3Layer.NR_RRC, "Measurement Report", node("UL-DCCH-Message", nrResults), facts = leg, uplink = true),
        )
    }

    /** A measurement on LTE's own carrier (B3, object 1), its event with [condition], and a report of it. */
    private fun measured(event: String, vararg condition: AsnNode, serving: Array<AsnNode>, cells: List<AsnNode> = emptyList(), trigger: String? = null): MessageFact {
        val sim = MessageFacts()
        val config = node(
            "measConfig",
            list("measObjectToAddModList", node("x", leaf("measObjectId", "1"), node("measObject", node("measObjectEUTRA", leaf("carrierFreq", "1300"))))),
            list(
                "reportConfigToAddModList",
                node(
                    "x", leaf("reportConfigId", "1"),
                    node("reportConfig", node("reportConfigEUTRA", *listOfNotNull(node("triggerType", node("event", node("eventId", node(event, *condition)))), trigger?.let { leaf("triggerQuantity", it) }).toTypedArray())),
                ),
            ),
            list("measIdToAddModList", node("x", leaf("measId", "1"), leaf("measObjectId", "1"), leaf("reportConfigId", "1"))),
        )
        facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("DL-DCCH-Message", node("rrcConnectionReconfiguration-r8", config)), facts = sim)
        val report = node(
            "measResults", leaf("measId", "1"), node("measResultPCell", *serving),
            *(if (cells.isEmpty()) emptyArray() else arrayOf(node("measResultNeighCells", list("measResultListEUTRA", *cells.toTypedArray())))),
        )
        return facts(L3Layer.LTE_RRC, "Measurement Report", node("UL-DCCH-Message", report), facts = sim, uplink = true).single()
    }

    @Test
    fun aReportClaimsOnlyWhatItsThresholdMeans() {
        fun rsrp(name: String, code: Int) = node(name, leaf("threshold-RSRP", "$code"))
        fun rsrq(name: String, code: Int) = node(name, leaf("threshold-RSRQ", "$code"))
        fun cell(pci: Int, rsrp: Int, rsrq: Int) = node("x", leaf("physCellId", "$pci"), node("measResult", leaf("rsrpResult", "$rsrp"), leaf("rsrqResult", "$rsrq")))
        val here = arrayOf(leaf("rsrpResult", "46"), leaf("rsrqResult", "14"))
        val seen = listOf(cell(245, 51, 24))
        // A5 whose first threshold is −43 dBm holds at any serving level: only the neighbour's one counts.
        assertEquals(
            fact(FactKind.MEAS_A5_ANY, "B3 · PCI 245 −90 dBm", "−95 dBm"),
            measured("eventA5", rsrp("a5-Threshold1", 97), rsrp("a5-Threshold2", 40), serving = here, cells = seen),
        )
        assertEquals(
            fact(FactKind.MEAS_A5, "B3 · PCI 245 −90 dBm", "−95 dBm"),
            measured("eventA5", rsrp("a5-Threshold1", 46), rsrp("a5-Threshold2", 40), serving = here, cells = seen),
        )
        // On RSRQ, its values stand beside the levels: −13 dB is below −11.5 dB, whatever the level.
        assertEquals(
            fact(FactKind.MEAS_A5, "B3 · PCI 245 −90 dBm −8 dB", "−95 dBm −13 dB"),
            measured("eventA5", rsrq("a5-Threshold1", 17), rsrq("a5-Threshold2", 3), serving = here, cells = seen, trigger = "rsrq"),
        )
        assertEquals(fact(FactKind.MEAS_A3, "B3 · PCI 245 −90 dBm −8 dB", "−95 dBm −13 dB"), measured("eventA3", leaf("a3-Offset", "4"), serving = here, cells = seen, trigger = "rsrq"))
        // A1 and A2 with their thresholds; an A1 above −140 dBm reports the serving cell as it is.
        assertEquals(fact(FactKind.MEAS_A1, "−112 dBm", "B3 · −95 dBm · −13 dB"), measured("eventA1", rsrp("a1-Threshold", 28), serving = here))
        assertEquals(fact(FactKind.MEAS_A2, "−11.5 dB", "B3 · −95 dBm · −13 dB"), measured("eventA2", rsrq("a2-Threshold", 17), serving = here))
        assertEquals(fact(FactKind.MEAS_SERVING, "A1", "B3 · −95 dBm · −13 dB"), measured("eventA1", rsrp("a1-Threshold", 0), serving = here))
        assertEquals(fact(FactKind.MEAS_SERVING, "A2", "B3 · −95 dBm · −13 dB"), measured("eventA2", rsrp("a2-Threshold", 97), serving = here))
        // Thresholds in each range of codes: NR's own, an EUTRA one in an NR configuration, UTRA and GERAN.
        fun edge(field: AsnNode, nr: Boolean = false) = Edge.of(field, nr).toString()
        assertEquals("−110 dBm", edge(node("a2-Threshold", leaf("rsrp", "46")), nr = true))
        assertEquals("−18 dB", edge(node("a2-Threshold", leaf("rsrq", "51")), nr = true))
        assertEquals("−5 dB SINR", edge(node("a2-Threshold", leaf("sinr", "36")), nr = true))
        assertEquals("−113 dBm", edge(node("b1-ThresholdEUTRA", leaf("rsrp", "27")), nr = true))
        assertEquals("−120 dBm", edge(node("b1-ThresholdNR-r15", leaf("nr-RSRP-r15", "36"))))
        assertEquals("−108 dBm", edge(node("b2-Threshold2", node("b2-Threshold2UTRA", leaf("utra-RSCP", "7")))))
        assertEquals("−103 dBm", edge(node("b1-Threshold", leaf("b1-ThresholdGERAN", "7"))))
    }

    @Test
    fun measurementsSayAtWhatLevels() {
        fun entry(vararg fields: AsnNode) = node("x", *fields)
        fun rsrp(name: String, code: Int) = node(name, leaf("threshold-RSRP", "$code"))
        fun report(id: Int, event: AsnNode, quantity: String = "rsrp") = entry(leaf("reportConfigId", "$id"), node("reportConfig", node("reportConfigEUTRA", node("triggerType", node("event", node("eventId", event))), leaf("triggerQuantity", quantity))))
        fun measured(vararg pairs: Pair<Int, Int>) = list("measIdToAddModList", *pairs.mapIndexed { index, (carrier, trigger) -> entry(leaf("measId", "${index + 1}"), leaf("measObjectId", "$carrier"), leaf("reportConfigId", "$trigger")) }.toTypedArray())
        val carriers = list(
            "measObjectToAddModList",
            entry(leaf("measObjectId", "1"), node("measObject", node("measObjectEUTRA", leaf("carrierFreq", "1300")))), entry(leaf("measObjectId", "2"), node("measObject", node("measObjectEUTRA", leaf("carrierFreq", "2850")))),
            entry(leaf("measObjectId", "3"), node("measObject", node("measObjectEUTRA", leaf("carrierFreq", "6400")))), entry(leaf("measObjectId", "4"), node("measObject", node("measObjectNR-r15", leaf("carrierFreq-r15", "372750")))),
            entry(leaf("measObjectId", "5"), node("measObject", node("measObjectNR-r15", leaf("carrierFreq-r15", "156510")))),
        )
        fun measures(reports: AsnNode, ids: AsnNode) =
            facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("DL-DCCH-Message", node("rrcConnectionReconfiguration-r8", node("measConfig", carriers, reports, ids))))
        // Two levels of one event on a carrier share the unit, the higher first; an A5 whose own threshold is out of reach
        // leaves the neighbour's alone, and one without any condition leaves just the carriers.
        assertEquals(
            listOf(fact(FactKind.MEASURES, "A1 B3 · A2 B3 < −110/−118 dBm · A5 B7/B20 > −105 dBm")),
            measures(
                list("reportConfigToAddModList", report(1, node("eventA2", rsrp("a2-Threshold", 22))), report(2, node("eventA2", rsrp("a2-Threshold", 30))), report(3, node("eventA5", rsrp("a5-Threshold1", 97), rsrp("a5-Threshold2", 35))), report(4, node("eventA1", rsrp("a1-Threshold", 0)))),
                measured(1 to 1, 1 to 2, 2 to 3, 3 to 3, 1 to 4),
            ),
        )
        // Levels and qualities of one event apart from each other.
        assertEquals(
            listOf(fact(FactKind.MEASURES, "A2 B3 < −110/−118 dBm / < −18 dB")),
            measures(
                list("reportConfigToAddModList", report(1, node("eventA2", rsrp("a2-Threshold", 22))), report(2, node("eventA2", node("a2-Threshold", leaf("threshold-RSRQ", "4")))), report(3, node("eventA2", rsrp("a2-Threshold", 30)))),
                measured(1 to 1, 1 to 2, 1 to 3),
            ),
        )
        // Offsets with their sign, by RSRQ where that is compared; one carrier's conditions apart from the other's.
        assertEquals(
            listOf(fact(FactKind.MEASURES, "A3 B3 +2/−10 dB · A3 B7 +1.5 dB RSRQ · A6 B20 +3 dB")),
            measures(
                list("reportConfigToAddModList", report(1, node("eventA3", leaf("a3-Offset", "-20"))), report(2, node("eventA3", leaf("a3-Offset", "4"))), report(3, node("eventA3", leaf("a3-Offset", "3")), "rsrq"), report(4, node("eventA6-r10", leaf("a6-Offset-r10", "6")))),
                measured(1 to 1, 1 to 2, 2 to 3, 3 to 4),
            ),
        )
        // The search for a 5G cell: the carriers with the level each needs.
        fun b1(id: Int, code: Int) = report(id, node("eventB1-NR-r15", node("b1-ThresholdNR-r15", leaf("nr-RSRP-r15", "$code"))))
        assertEquals(listOf(fact(FactKind.LOOK_FOR_NR, "n3 > −105 dBm · n28 > −115 dBm")), measures(list("reportConfigToAddModList", b1(1, 51), b1(2, 41)), measured(4 to 1, 5 to 2)))
        assertEquals(listOf(fact(FactKind.LOOK_FOR_NR, "n3/n28")), measures(list("reportConfigToAddModList", b1(1, 0)), measured(4 to 1, 5 to 1)))
    }

    @Test
    fun idleLevelsAreAboveTheCellsOwnMinimum() {
        val sim = MessageFacts()
        val sib3 = node(
            "sib3", node("cellReselectionServingFreqInfo", leaf("s-NonIntraSearch", "5"), leaf("threshServingLow", "2"), leaf("cellReselectionPriority", "5")),
            node("intraFreqCellReselectionInfo", leaf("q-RxLevMin", "-60")),
        )
        fun broadcast(sib: AsnNode, pci: Int = 1) = sim.of(L3Message(1, 0, 1, L3Layer.LTE_RRC, false, "BCCH-DL-SCH", "System Information", null, pci, 1300, ByteArray(0))) { node("BCCH-DL-SCH-Message", sib) }
        // Without the cell's SIB1 its minimum is unknown: SIB3's own is for neighbours.
        assertEquals(listOf(fact(FactKind.OWN_PRIORITY, "5")), broadcast(sib3))
        val sib1 = node("systemInformationBlockType1", node("cellAccessRelatedInfo"), node("cellSelectionInfo", leaf("q-RxLevMin", "-64")), node("nonCriticalExtension", node("cellSelectionInfo-v920", leaf("q-QualMin-r9", "-20"))))
        sim.of(L3Message(1, 0, 1, L3Layer.LTE_RRC, false, "BCCH-DL-SCH", "System Information Block Type 1", null, 1, 1300, ByteArray(0))) { node("BCCH-DL-SCH-Message", sib1) }
        assertEquals(listOf(fact(FactKind.OWN_PRIORITY, "5"), fact(FactKind.IDLE_SEARCH, "−118 dBm"), fact(FactKind.IDLE_LEAVE, "−124 dBm")), broadcast(sib3))
        assertEquals("another cell", listOf(fact(FactKind.OWN_PRIORITY, "5")), broadcast(sib3, pci = 2))
        // Rel-9's values for level and quality take over; a quality threshold decides alone.
        val later = node("sib3", *sib3.children.toTypedArray(), node("s-NonIntraSearch-v920", leaf("s-NonIntraSearchP-r9", "7"), leaf("s-NonIntraSearchQ-r9", "4")), leaf("threshServingLowQ-r9", "3"))
        assertEquals(listOf(fact(FactKind.OWN_PRIORITY, "5"), fact(FactKind.IDLE_SEARCH, "−114 dBm / −16 dB"), fact(FactKind.IDLE_LEAVE, "−17 dB")), broadcast(later))
        // 5G's SIB2, against its own SIB1.
        fun nr(name: String, tree: AsnNode) = sim.of(L3Message(1, 0, 1, L3Layer.NR_RRC, false, "BCCH-DL-SCH", name, null, 1, 156510, ByteArray(0))) { tree }
        nr("SIB1", node("sib1", node("cellSelectionInfo", leaf("q-RxLevMin", "-59"))))
        assertEquals(
            listOf(fact(FactKind.OWN_PRIORITY, "6"), fact(FactKind.IDLE_SEARCH, "−112 dBm"), fact(FactKind.IDLE_LEAVE, "−108 dBm")),
            nr("SIB2", node("SIB2", node("cellReselectionServingFreqInfo", leaf("s-NonIntraSearchP", "3"), leaf("threshServingLowP", "5"), leaf("cellReselectionPriority", "6")))),
        )
    }

    @Test
    fun carriersPastTheOldListsLimits() {
        fun entry(vararg fields: AsnNode) = node("x", *fields)
        // SIB5 as US and German cells send it: EARFCNs past 65535 and sub-priorities in parallel lists, and Rel-12's second list.
        val sib5 = node(
            "BCCH-DL-SCH-Message",
            node(
                "sib5",
                list(
                    "interFreqCarrierFreqList", entry(leaf("dl-CarrierFreq", "2850"), leaf("cellReselectionPriority", "6")), entry(leaf("dl-CarrierFreq", "65535"), leaf("cellReselectionPriority", "5")),
                ),
                node("lateNonCriticalExtension", node("nonCriticalExtension", list("interFreqCarrierFreqList-v9e0", entry(), entry(leaf("dl-CarrierFreq-v9e0", "66786"))))),
                list("interFreqCarrierFreqListExt-r12", entry(leaf("dl-CarrierFreq-r12", "6400"), leaf("cellReselectionPriority-r12", "2")), entry(leaf("dl-CarrierFreq-r12", "1300"), leaf("cellReselectionPriority-r12", "6"))),
                list("interFreqCarrierFreqList-v1310", entry(), entry(leaf("cellReselectionSubPriority-r13", "oDot2"))),
                list("interFreqCarrierFreqListExt-v1310", entry(), entry(leaf("cellReselectionSubPriority-r13", "oDot4"))),
            ),
        )
        assertEquals(listOf(fact(FactKind.LTE_CARRIERS, "B3 › B7 › B66 › B20")), facts(L3Layer.LTE_RRC, "System Information", sib5))
        // The same in a release and in measurements, of which LTE has a second list too (IDs from 33).
        val release = node(
            "DL-DCCH-Message",
            node(
                "idleModeMobilityControlInfo",
                list("freqPriorityListEUTRA", entry(leaf("carrierFreq", "65535"), leaf("cellReselectionPriority", "4")), entry(leaf("carrierFreq", "5035"), leaf("cellReselectionPriority", "0"))),
                list("freqPriorityListExtEUTRA-r12", entry(leaf("carrierFreq-r12", "850"), leaf("cellReselectionPriority-r12", "3"))),
            ),
            node("idleModeMobilityControlInfo-v9e0", list("freqPriorityListEUTRA-v9e0", entry(leaf("carrierFreq-v9e0", "68711")), entry())),
        )
        assertEquals(listOf(fact(FactKind.PRIORITIES, "B71 › B2 › B12")), facts(L3Layer.LTE_RRC, "RRC Connection Release", release))
        assertEquals(
            listOf(fact(FactKind.REDIRECT, "B66 · 66786")),
            facts(L3Layer.LTE_RRC, "RRC Connection Release", node("DL-DCCH-Message", node("redirectedCarrierInfo-v9e0", leaf("eutra-v9e0", "66786")))),
        )
        val sim = MessageFacts()
        val config = node(
            "measConfig",
            list("measObjectToAddModList", entry(leaf("measObjectId", "1"), node("measObject", node("measObjectEUTRA", leaf("carrierFreq", "65535"))))),
            list("measObjectToAddModList-v9e0", entry(node("measObjectEUTRA-v9e0", leaf("carrierFreq-v9e0", "66811")))),
            list("reportConfigToAddModList", entry(leaf("reportConfigId", "30"), node("reportConfig", node("eventId", node("eventA3", leaf("a3-Offset", "4")))))),
            list("measIdToAddModListExt-r12", entry(leaf("measId-v1250", "33"), leaf("measObjectId-r12", "1"), leaf("reportConfigId-r12", "30"))),
        )
        assertEquals(
            listOf(fact(FactKind.MEASURES, "A3 B66 +2 dB")),
            facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("DL-DCCH-Message", node("rrcConnectionReconfiguration-r8", config)), facts = sim),
        )
        val report = node(
            "measResults", leaf("measId", "32"), leaf("measId-v1250", "33"), node("measResultPCell", leaf("rsrpResult", "40")),
            node("measResultNeighCells", list("measResultListEUTRA", entry(leaf("physCellId", "7"), node("measResult", leaf("rsrpResult", "46"))))),
        )
        assertEquals(listOf(fact(FactKind.MEAS_A3, "B66 · PCI 7 −95 dBm", "−101 dBm")), facts(L3Layer.LTE_RRC, "Measurement Report", node("UL-DCCH-Message", report), facts = sim, uplink = true))
        // Without the real channel anywhere, no number is made up.
        val unknown = node("DL-DCCH-Message", node("mobilityControlInfo", leaf("targetPhysCellId", "7"), node("carrierFreq", leaf("dl-CarrierFreq", "65535"))))
        assertEquals("LTE · PCI 7", facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", unknown).single().args.single())
    }

    @Test
    fun accessBarringGoesByTheSetsInUse() {
        fun sib1(vararg info: AsnNode, networks: Int = 1) = node(
            "sib1",
            node("cellAccessRelatedInfo", list("plmn-IdentityInfoList", node("x", list("plmn-IdentityList", *(1..networks).map { node("x", digits("mcc", "440"), digits("mnc", "0$it")) }.toTypedArray())))),
            node("uac-BarringInfo", *info),
        )
        fun sets(vararg rates: String) = list("uac-BarringInfoSetList", *rates.map { node("x", leaf("uac-BarringFactor", it), leaf("uac-BarringTime", "s4")) }.toTypedArray())
        fun category(number: Int, index: Int) = node("x", leaf("accessCategory", "$number"), leaf("uac-barringInfoSetIndex", "$index"))
        fun barring(tree: AsnNode) = facts(L3Layer.NR_RRC, "SIB1", node("BCCH-DL-SCH-Message", tree)).filter { it.kind.name.startsWith("BARRING") }
        // Sets no category points to say nothing (the third, a full bar), nor does an index past the last set.
        assertEquals(
            listOf(fact(FactKind.BARRING_SIGNALLING, "90"), fact(FactKind.BARRING_SMS, "90"), fact(FactKind.BARRING_DATA, "50")),
            barring(sib1(list("uac-BarringForCommon", category(3, 1), category(6, 1), category(7, 2), category(4, 8)), sets("p90", "p50", "p00"))),
        )
        assertEquals(emptyList<MessageFact>(), barring(sib1(sets("p00"))))
        assertEquals(listOf(fact(FactKind.BARRING_EMERGENCY)), barring(sib1(list("uac-BarringForCommon", category(2, 1)), sets("p00"))))
        assertEquals(listOf(fact(FactKind.BARRING_ACCESS, "25")), barring(sib1(list("uac-BarringForCommon", category(3, 1), category(4, 1), category(6, 1), category(7, 1)), sets("p25"))))
        // One of two networks has its own list: the common one is the other's.
        val own = list("uac-BarringPerPLMN-List", node("x", leaf("plmn-IdentityIndex", "2"), node("uac-ACBarringListType", list("uac-ImplicitACBarringList", leaf("x", "8"), leaf("x", "2")))))
        assertEquals(
            listOf(fact(FactKind.BARRING_ACCESS, "440-02 · 50"), fact(FactKind.BARRING_DATA, "90")),
            barring(sib1(list("uac-BarringForCommon", category(7, 1)), own, sets("p90", "p50"), networks = 2)),
        )
    }

    @Test
    fun aFiveGCellSaysItsBeamsAndWhomItServesAlone() {
        fun network(mnc: String, vararg more: AsnNode) = node("x", list("plmn-IdentityList", node("x", digits("mcc", "001"), digits("mnc", mnc))), *more)
        fun sib1(positions: AsnNode?, vararg networks: AsnNode) = facts(
            L3Layer.NR_RRC, "SIB1",
            node("BCCH-DL-SCH-Message", node("sib1", node("cellAccessRelatedInfo", list("plmn-IdentityInfoList", *networks)), *listOfNotNull(positions?.let { node("ssb-PositionsInBurst", *it.children.toTypedArray()) }).toTypedArray())),
        ).filter { it.kind != FactKind.CELL && it.kind != FactKind.SHARED_NETWORK }
        val area = leaf("trackingAreaCode", "00000c (24 bits)")
        assertEquals(listOf(fact(FactKind.SSB_BEAMS, "6")), sib1(node("x", leaf("inOneGroup", "'11111100'B")), network("01", area)))
        // Above 6 GHz SIB1 has one bitmap for all its groups; one beam is not worth a word.
        assertEquals(listOf(fact(FactKind.SSB_BEAMS, "24")), sib1(node("x", leaf("inOneGroup", "'11110000'B"), leaf("groupPresence", "'11111100'B")), network("01", area)))
        assertEquals(emptyList<MessageFact>(), sib1(node("x", leaf("inOneGroup", "'00010000'B")), network("01", area)))
        assertEquals(listOf(fact(FactKind.NSA_ONLY)), sib1(null, network("01")))
        assertEquals(listOf(fact(FactKind.NSA_ONLY_FOR, "001-02")), sib1(null, network("01", area), network("02")))
        // A cell being added gives them in a bitmap of its range's size.
        val sync = node("reconfigurationWithSync", node("spCellConfigCommon", leaf("physCellId", "748"), node("ssb-PositionsInBurst", leaf("longBitmap", "ff00000000000001 (64 bits)"))))
        assertEquals(
            listOf(fact(FactKind.NR_CELL, "PCI 748"), fact(FactKind.SSB_BEAMS, "9")),
            facts(L3Layer.NR_RRC, "RRC Reconfiguration", node("DL-DCCH-Message", node("secondaryCellGroup", node("spCellConfig", sync)))),
        )
    }

    @Test
    fun registeringSaysWhereThePhoneComesFromAndWhatFailedToResume() {
        fun status(lte: String, nr: String) = node("ueStatus", leaf("n1Mode", nr), leaf("s1Mode", lte))
        assertEquals(
            listOf(fact(FactKind.TAU_NEW_AREA), fact(FactKind.FROM_NR)),
            facts(L3Layer.LTE_EMM, "Tracking Area Update Request", node("EMM", leaf("epsUpdateType", "0 (TA updating)"), status("registered", "registered")), uplink = true),
        )
        fun registration(type: String, lte: String) = facts(L3Layer.NR_MM, "Registration Request", node("5GMM", leaf("messageType", "0x41"), leaf("registrationType", type), status(lte, "registered")), uplink = true)
        assertEquals(listOf(fact(FactKind.TAU_NEW_AREA), fact(FactKind.FROM_LTE)), registration("2 (mobility registration updating)", "registered"))
        assertEquals(listOf(fact(FactKind.TAU_NEW_AREA)), registration("2 (mobility registration updating)", "not registered"))
        assertEquals(listOf(fact(FactKind.REGISTRATION)), registration("1 (initial registration)", "registered"))
        // Sessions left without data, with the reason where the network gives one.
        val accept = node(
            "5GMM", leaf("messageType", "0x4e"), leaf("pduSessionReactivationResult", "failed: 1, 5"),
            list("pduSessionReactivationResultErrorCause", node("x", leaf("pduSessionIdentity", "5"), leaf("mmCause", "22 (congestion)"))),
        )
        assertEquals(listOf(fact(FactKind.SESSION_NOT_RESUMED, "1"), fact(FactKind.SESSION_NOT_RESUMED_BECAUSE, "5", "congestion")), facts(L3Layer.NR_MM, "Service Accept", accept))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.NR_MM, "Service Accept", node("5GMM", leaf("messageType", "0x4e"), leaf("pduSessionReactivationResult", "none failed"))))
        // How long to wait after a refusal, in each unit; "deactivated" means until the phone is switched off.
        fun refused(timer: String) = facts(L3Layer.LTE_ESM, "PDN Connectivity Reject", node("ESM", leaf("esmCause", "26 (insufficient resources)"), leaf("t3396Value", timer))).drop(1)
        assertEquals(listOf(fact(FactKind.RETRY, "30")), refused("30 min"))
        assertEquals(listOf(fact(FactKind.RETRY_HOURS, "2")), refused("2 h"))
        assertEquals(listOf(fact(FactKind.RETRY_SECONDS, "40")), refused("40 s"))
        assertEquals(listOf(fact(FactKind.RETRY_OFF)), refused("deactivated"))
        assertEquals(emptyList<MessageFact>(), refused("0 s"))
        val session = node("5GSM", leaf("extendedProtocolDiscriminator", "5GS session management"), leaf("messageType", "0xc3"), leaf("smCause", "69 (insufficient resources for specific slice)"), leaf("backOffTimerValue", "12 min"))
        assertEquals(listOf(fact(FactKind.REJECTED_BECAUSE, "insufficient resources for specific slice"), fact(FactKind.RETRY, "12")), facts(L3Layer.NR_SM, "PDU Session Establishment Reject", session))
    }

    @Test
    fun aCellForStaffOnlyNamesTheNetwork() {
        fun sib1(vararg use: String) = node(
            "BCCH-DL-SCH-Message",
            node(
                "systemInformationBlockType1",
                node(
                    "cellAccessRelatedInfo",
                    // The second network leaves out its MCC, the same as before it.
                    list("plmn-IdentityList", *use.mapIndexed { index, value ->
                        node("x", node("plmn-Identity", *listOfNotNull(digits("mcc", "440").takeIf { index == 0 }, digits("mnc", "1$index")).toTypedArray()), leaf("cellReservedForOperatorUse", value))
                    }.toTypedArray()),
                ),
            ),
        )
        fun use(vararg values: String) = facts(L3Layer.LTE_RRC, "System Information Block Type 1", sib1(*values)).filter { it.kind.name.startsWith("OPERATOR") }
        assertEquals(listOf(fact(FactKind.OPERATOR_ONLY_FOR, "440-11")), use("notReserved", "reserved"))
        assertEquals(listOf(fact(FactKind.OPERATOR_ONLY)), use("reserved", "reserved"))
        assertEquals(emptyList<MessageFact>(), use("notReserved", "notReserved"))
    }

    @Test
    fun whatAConnectionIsSetTo() {
        val sim = MessageFacts()
        fun drx(setting: AsnNode) = node("DL-DCCH-Message", node("rrcConnectionReconfiguration-r8", node("radioResourceConfigDedicated", node("mac-MainConfig", node("explicitValue", node("drx-Config", setting))))))
        val on = drx(node("setup", leaf("onDurationTimer", "psf10"), leaf("drx-InactivityTimer", "psf200"), node("longDRX-CycleStartOffset", leaf("sf320", "95"))))
        // DRX is reported when set up and when changed, not when the same setting is resent.
        assertEquals(listOf(fact(FactKind.DRX_ON, "320", "200")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", on, facts = sim))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", on, facts = sim))
        assertEquals(listOf(fact(FactKind.DRX_OFF)), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", drx(node("release")), facts = sim))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", drx(node("release")), facts = MessageFacts()))
        // The NR leg added with a split bearer: uplink on NR, also on LTE above 3200 bytes; the power left to LTE.
        val split = node(
            "DL-DCCH-Message",
            node("nr-Config-r15", node("setup", leaf("p-MaxEUTRA-r15", "23"))),
            node("nr-RadioBearerConfig1-r15", list("drb-ToAddModList", node("x", node("pdcp-Config", node("moreThanOneRLC", node("primaryPath", leaf("cellGroup", "1")), leaf("ul-DataSplitThreshold", "b3200")))))),
        )
        assertEquals(
            listOf(fact(FactKind.UPLINK_NR), fact(FactKind.UPLINK_SPLIT, "3200"), fact(FactKind.POWER_LTE, "23")),
            facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", split, facts = sim),
        )
        val onLte = node("RadioBearerConfig", list("drb-ToAddModList", node("x", node("pdcp-Config", node("moreThanOneRLC", node("primaryPath", leaf("cellGroup", "0")), leaf("ul-DataSplitThreshold", "infinity"))))))
        assertEquals(listOf(fact(FactKind.UPLINK_LTE)), facts(L3Layer.NR_RRC, "Radio Bearer Config (PDU)", onLte))
        // The bands a capability enquiry asks about.
        val enquiry = node(
            "DL-DCCH-Message",
            list("requestedFrequencyBands-r11", leaf("x", "3"), leaf("x", "1"), leaf("x", "20")),
            list("requestedFreqBandsNR-MRDC-r15", node("x", node("bandInformationNR", leaf("bandNR", "78"))), node("x", node("bandInformationEUTRA", leaf("bandEUTRA", "7")))),
        )
        assertEquals(listOf(fact(FactKind.BANDS_ASKED, "B1 B3 B7 B20 · n78")), facts(L3Layer.LTE_RRC, "UE Capability Enquiry", enquiry))
        // And whether the UE should report how it switches its uplink transmitter between carriers.
        val nrEnquiry = node(
            "DL-DCCH-Message",
            list("frequencyBandListFilter", node("x", node("bandInformationNR", leaf("bandNR", "78"))), node("x", node("bandInformationNR", leaf("bandNR", "1")))),
            node("ue-CapabilityEnquiryExt", node("capabilityRequestFilterCommon", leaf("uplinkTxSwitchRequest-r16", "true"))),
        )
        assertEquals(
            listOf(fact(FactKind.BANDS_ASKED, "n1 n78"), fact(FactKind.UL_TX_SWITCH_ASKED)),
            facts(L3Layer.NR_RRC, "UE Capability Enquiry", nrEnquiry),
        )
        // The rest of an enquiry: which RATs, how many carriers at once, what else to include or omit, and whether
        // segmentation is allowed.
        val whole = node(
            "DL-DCCH-Message",
            list(
                "ue-CapabilityRAT-RequestList",
                node(
                    "x", leaf("rat-Type", "nr"),
                    list("frequencyBandListFilter", node("x", node("bandInformationNR", leaf("bandNR", "78"), leaf("maxCarriersRequestedDL", "3"), leaf("maxCarriersRequestedUL", "2")))),
                    node("nonCriticalExtension", leaf("srs-SwitchingTimeRequest", "true")),
                ),
                node("x", leaf("rat-Type", "eutra-nr")),
            ),
            node("ue-CapabilityEnquiryExt", node("capabilityRequestFilterCommon", node("mrdc-Request", leaf("omitEN-DC", "true"), leaf("includeNR-DC", "true"))), leaf("rrc-SegAllowed-r16", "enabled")),
        )
        assertEquals(
            listOf(
                fact(FactKind.CAPS_ASKED, "5G · EN-DC"), fact(FactKind.BANDS_ASKED, "n78"), fact(FactKind.CARRIERS_ASKED, "3", "2"), fact(FactKind.SRS_TIME_ASKED),
                fact(FactKind.NR_DC_ASKED), fact(FactKind.ENDC_OMITTED), fact(FactKind.SEGMENTS_ALLOWED),
            ),
            facts(L3Layer.NR_RRC, "UE Capability Enquiry", whole),
        )
        // LTE's enquiry lists the RATs in a row.
        val lteWhole = node("DL-DCCH-Message", list("ue-CapabilityRequest", leaf("x", "eutra"), leaf("x", "eutra-nr"), leaf("x", "utra")), leaf("requestedMaxCCsDL-r13", "5"), leaf("eutra-nr-only-r15", "true"))
        assertEquals(
            listOf(fact(FactKind.CAPS_ASKED, "LTE · EN-DC · 3G"), fact(FactKind.CARRIERS_ASKED_DOWN, "5"), fact(FactKind.ENDC_ONLY_ASKED)),
            facts(L3Layer.LTE_RRC, "UE Capability Enquiry", lteWhole),
        )
        // The UE's answer in one line: LTE category is the highest any release field names; NR power classes by band.
        val answer = node(
            "UL-DCCH-Message",
            list(
                "ue-CapabilityRAT-ContainerList",
                node(
                    "x", leaf("rat-Type", "eutra"),
                    node("ueCapabilityRAT-Container", leaf("ue-Category", "4"), leaf("ue-CategoryDL-r12", "12"), leaf("ue-CategoryUL-r12", "13"), leaf("ue-CategoryDL-v1450", "20"), leaf("ue-CategoryUL-v1430", "n18")),
                ),
                node(
                    "x", leaf("rat-Type", "nr"),
                    node(
                        "ue-CapabilityRAT-Container", leaf("accessStratumRelease", "rel17"), node("ims-Parameters", node("ims-ParametersFRX-Diff", leaf("voiceOverNR", "supported"))),
                        list(
                            "supportedBandListNR",
                            node("x", leaf("bandNR", "78"), leaf("ue-PowerClass", "pc2")), node("x", leaf("bandNR", "1"), leaf("ue-PowerClass", "pc3")),
                            node("x", leaf("bandNR", "41"), leaf("ue-PowerClass", "pc2"), leaf("ue-PowerClass-v1610", "pc1dot5")),
                        ),
                    ),
                ),
                node("x", leaf("rat-Type", "eutra-nr"), node("ue-CapabilityRAT-Container")),
            ),
        )
        assertEquals(
            listOf(fact(FactKind.CAPS_SENT, "LTE Cat 20/18 · 5G Rel-17 · VoNR · PC2 n78/n41 · PC1.5 n41 · EN-DC")),
            facts(L3Layer.NR_RRC, "UE Capability Information", answer, uplink = true),
        )
        val older = node("UL-DCCH-Message", list("ue-CapabilityRAT-ContainerList", node("x", leaf("rat-Type", "utra"), leaf("ueCapabilityRAT-Container", "4000")), node("x", leaf("rat-Type", "geran-cs")), node("x", leaf("rat-Type", "geran-ps"))))
        assertEquals(listOf(fact(FactKind.CAPS_SENT, "3G · 2G")), facts(L3Layer.LTE_RRC, "UE Capability Information", older, uplink = true))
        // DL 1024-QAM after the RAT that has it: LTE per band of a combination (-v1530), NR per band.
        val qam = node(
            "UL-DCCH-Message",
            list(
                "ue-CapabilityRAT-ContainerList",
                node(
                    "x", leaf("rat-Type", "eutra"),
                    node(
                        "ueCapabilityRAT-Container", leaf("ue-CategoryDL-v1350", "22"), leaf("ue-CategoryUL-v1430", "n18"),
                        list("supportedBandCombinationReduced-v1530", node("x", list("bandParameterList-v1530", node("x", leaf("dl-1024QAM-r15", "supported"))))),
                    ),
                ),
                node(
                    "x", leaf("rat-Type", "nr"),
                    node("ue-CapabilityRAT-Container", leaf("accessStratumRelease", "rel17"), list("supportedBandListNR", node("x", leaf("bandNR", "78"), leaf("pdsch-1024QAM-2MIMO-FR1-r17", "supported")))),
                ),
            ),
        )
        assertEquals(
            listOf(fact(FactKind.CAPS_SENT, "LTE Cat 22/18 ↓1024QAM · 5G Rel-17 ↓1024QAM")),
            facts(L3Layer.LTE_RRC, "UE Capability Information", qam, uplink = true),
        )
        // The reports the network requests, and the ones the UE says it has stored.
        assertEquals(
            listOf(fact(FactKind.REPORT_ASKED_RACH)),
            facts(L3Layer.LTE_RRC, "UE Information Request", node("DL-DCCH-Message", leaf("rach-ReportReq-r9", "true"), leaf("rlf-ReportReq-r9", "false"))),
        )
        assertEquals(
            listOf(fact(FactKind.REPORT_ASKED_DROP), fact(FactKind.REPORT_ASKED_HISTORY)),
            facts(L3Layer.NR_RRC, "UE Information Request", node("DL-DCCH-Message", leaf("rlf-ReportReq-r16", "true"), leaf("mobilityHistoryReportReq-r16", "true"))),
        )
        assertEquals(
            listOf(fact(FactKind.REPORT_WAITING_DROP)),
            facts(L3Layer.LTE_RRC, "RRC Connection Setup Complete", node("UL-DCCH-Message", leaf("rlf-InfoAvailable-r10", "true")), uplink = true),
        )
        assertEquals(
            listOf(fact(FactKind.REPORT_WAITING_DROP), fact(FactKind.REPORT_WAITING_LOGGED)),
            facts(L3Layer.NR_RRC, "RRC Reconfiguration Complete", node("UL-DCCH-Message", leaf("rlf-InfoAvailable-r16", "true"), leaf("logMeasAvailable-r16", "true")), uplink = true),
        )
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.NR_RRC, "RRC Reconfiguration Complete", node("UL-DCCH-Message"), uplink = true))
        // The UE's stored RLF and RACH reports, sent on request.
        val kept = node(
            "UL-DCCH-Message",
            node(
                "rlf-Report-r9",
                node("measResultLastServCell-r9", leaf("rsrpResult-r9", "23")),
                node("failedPCellId-r10", node("cellGlobalId-r10", leaf("cellIdentity", bits(105005L * 256 + 208, 28)))),
                leaf("connectionFailureType-r10", "rlf"), node("basicFields-r11", leaf("rlf-Cause-r11", "t310-Expiry")),
            ),
        )
        assertEquals(listOf(fact(FactKind.REPORT_DROP, "T310 · eNB 105005/208 · −118 dBm")), facts(L3Layer.LTE_RRC, "UE Information Response", kept, uplink = true))
        val access = node("UL-DCCH-Message", node("rach-Report-r9", leaf("numberOfPreamblesSent-r9", "2"), leaf("contentionDetected-r9", "false")))
        assertEquals(listOf(fact(FactKind.REPORT_RACH, "2")), facts(L3Layer.LTE_RRC, "UE Information Response", access, uplink = true))
    }

    @Test
    fun carriersAggregatedWithWhatEachIs() {
        val sim = MessageFacts()
        fun scell(index: Int, channel: Int, width: String, layers: Boolean = false, uplink: Boolean = false) = node(
            "x", leaf("sCellIndex-r10", "$index"), node("cellIdentification-r10", leaf("physCellId-r10", "55"), leaf("dl-CarrierFreq-r10", "$channel")),
            node(
                "radioResourceConfigCommonSCell-r10", node("nonUL-Configuration-r10", leaf("dl-Bandwidth-r10", width)),
                *(if (uplink) arrayOf(node("ul-Configuration-r10", leaf("ul-CyclicPrefixLength-r10", "len1"))) else emptyArray()),
            ),
            *(if (layers) arrayOf(node("antennaInfoDedicatedSCell-v10i0", leaf("maxLayersMIMO-r10", "fourLayers"))) else emptyArray()),
        )
        // Added: each carrier with its bandwidth, four layers and uplink where present.
        val add = node("DL-DCCH-Message", list("sCellToAddModList-r10", scell(1, 2850, "n100", layers = true), scell(2, 6400, "n50", uplink = true)))
        assertEquals(listOf(fact(FactKind.CA, "+B7 (20 MHz, 4×4) +B20 (10 MHz, UL)")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", add, facts = sim))
        // Released: only the index is in the message; the band is remembered from the add. An unseen index is counted.
        val release = node("DL-DCCH-Message", list("sCellToReleaseList-r10", leaf("x", "2")))
        assertEquals(listOf(fact(FactKind.CA_RELEASED, "−B20")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", release, facts = sim))
        assertEquals(listOf(fact(FactKind.CA_RELEASED, "−1")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", release, facts = sim))
        // NR: the SCell bandwidth from its carrier; link settings reported on every message that sets them.
        fun secondary(index: Int, band: Int, blocks: Int) = node(
            "x", leaf("sCellIndex", "$index"),
            node("sCellConfigCommon", node("downlinkConfigCommon", node("frequencyInfoDL", list("frequencyBandList", leaf("x", "$band")), list("scs-SpecificCarrierList", node("x", leaf("subcarrierSpacing", "kHz15"), leaf("carrierBandwidth", "$blocks")))))),
        )
        val dedicated = node(
            "spCellConfigDedicated",
            node("initialDownlinkBWP", node("pdsch-Config", node("setup", leaf("dmrs-Position", "pos1")))),
            list("downlinkBWP-ToAddModList", node("x", node("bwp-Dedicated", node("pdsch-Config", node("setup", leaf("mcs-Table", "qam256")))))),
            node("uplinkConfig", list("uplinkBWP-ToAddModList", node("x", node("bwp-Dedicated", node("pusch-Config", node("setup", leaf("maxRank", "2"), leaf("mcs-Table", "qam256"))))))),
        )
        val nrAdd = node("DL-DCCH-Message", node("masterCellGroup", node("spCellConfig", dedicated), list("sCellToAddModList", secondary(1, 1, 106))))
        assertEquals(
            listOf(fact(FactKind.NR_LINK, "↓256QAM · ↑256QAM · ↑MIMO"), fact(FactKind.NR_CA, "+n1 (20 MHz)")),
            facts(L3Layer.NR_RRC, "RRC Reconfiguration", nrAdd, facts = sim),
        )
        val nrRelease = node("DL-DCCH-Message", node("masterCellGroup", node("spCellConfig", dedicated), list("sCellToReleaseList", leaf("x", "1"))))
        assertEquals(
            listOf(fact(FactKind.NR_LINK, "↓256QAM · ↑256QAM · ↑MIMO"), fact(FactKind.NR_CA_RELEASED, "−n1")),
            facts(L3Layer.NR_RRC, "RRC Reconfiguration", nrRelease, facts = sim),
        )
        // LTE link: the 256QAM CQI table for downlink, 256QAM uplink set up and later released.
        fun physical(vararg parts: AsnNode) = node("DL-DCCH-Message", node("rrcConnectionReconfiguration-r8", node("radioResourceConfigDedicated", node("physicalConfigDedicated", *parts))))
        val both = physical(node("cqi-ReportConfigPCell-v1250", leaf("altCQI-Table-r12", "allSubframes")), node("pusch-ConfigDedicated-v1430", node("enable256QAM-r14", node("setup"))))
        assertEquals(listOf(fact(FactKind.LTE_LINK, "↓256QAM · ↑256QAM")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", both, facts = sim))
        // Sent again (next connection or a repeat): reported again; nothing is remembered.
        assertEquals(listOf(fact(FactKind.LTE_LINK, "↓256QAM · ↑256QAM")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", both, facts = sim))
        val less = physical(node("pusch-ConfigDedicated-v1430", node("enable256QAM-r14", node("release"))))
        assertEquals(listOf(fact(FactKind.LTE_LINK, "↑256QAM off")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", less, facts = sim))
        // The 1024QAM table (Rel-15) overrides the 256QAM one beside it.
        val most = physical(node("cqi-ReportConfigPCell-v1250", leaf("altCQI-Table-r12", "allSubframes")), node("cqi-ReportConfig-v1530", leaf("altCQI-Table-1024QAM-r15", "allSubframes")))
        assertEquals(listOf(fact(FactKind.LTE_LINK, "↓1024QAM")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", most, facts = sim))
        // The transmission mode, and four layers from the Rel-10 field beside the configuration.
        val four = node(
            "DL-DCCH-Message",
            node(
                "rrcConnectionReconfiguration-r8", node("radioResourceConfigDedicated", node("physicalConfigDedicated", node("antennaInfo-r10", node("explicitValue-r10", leaf("transmissionMode-r10", "tm9-v1020"))))),
                node("nonCriticalExtension", node("antennaInfoDedicatedPCell-v10i0", leaf("maxLayersMIMO-r10", "fourLayers"))),
            ),
        )
        assertEquals(listOf(fact(FactKind.LTE_LINK, "TM9 · ↓4×4")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", four, facts = sim))
        // Secondary cells: the same settings with the carriers that have them, also where a later message changes a cell.
        fun changed(index: Int, vararg more: AsnNode) = node("x", leaf("sCellIndex-r10", "$index"), node("radioResourceConfigDedicatedSCell-r10", node("physicalConfigDedicatedSCell-r10", *more)))
        val table = node("cqi-ReportConfigSCell-v1250", leaf("altCQI-Table-r12", "allSubframes"))
        facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", add, facts = sim)
        val later = node("DL-DCCH-Message", list("sCellToAddModList-r10", changed(1, table, node("pusch-ConfigDedicatedSCell-v1430", node("enable256QAM-r14", node("setup")))), changed(2, table), changed(5, table)))
        assertEquals(listOf(fact(FactKind.SCELL_LINK, "↓256QAM B7/B20/SCell 5 · ↑256QAM B7")), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", later, facts = sim))
        fun nrSecondary(index: Int, vararg up: AsnNode) = node(
            "x", leaf("sCellIndex", "$index"),
            node(
                "sCellConfigDedicated", node("initialDownlinkBWP", node("pdsch-Config", node("setup", leaf("mcs-Table", "qam256")))),
                *(if (up.isEmpty()) emptyArray() else arrayOf(node("uplinkConfig", node("initialUplinkBWP", node("pusch-Config", node("setup", *up)))))),
            ),
        )
        facts(L3Layer.NR_RRC, "RRC Reconfiguration", nrAdd, facts = sim)
        assertEquals(
            listOf(fact(FactKind.SCELL_LINK, "↓256QAM n1/SCell 2 · ↑DFT-s-OFDM n1")),
            facts(L3Layer.NR_RRC, "RRC Reconfiguration", node("DL-DCCH-Message", node("masterCellGroup", list("sCellToAddModList", nrSecondary(1, leaf("transformPrecoder", "enabled")), nrSecondary(2)))), facts = sim),
        )
        // NR's uplink MCS table depends on the waveform: with DFT-s-OFDM the transform precoder table applies.
        fun uplink(vararg fields: AsnNode) = node("DL-DCCH-Message", node("masterCellGroup", node("spCellConfig", node("spCellConfigDedicated", node("uplinkConfig", node("initialUplinkBWP", node("pusch-Config", node("setup", *fields))))))))
        fun nrLink(vararg fields: AsnNode) = facts(L3Layer.NR_RRC, "RRC Reconfiguration", uplink(*fields), facts = sim)
        // The waveform itself is reported too: a message often carries only that switch.
        assertEquals(listOf(fact(FactKind.NR_LINK, "↑256QAM · ↑DFT-s-OFDM")), nrLink(leaf("transformPrecoder", "enabled"), leaf("mcs-TableTransformPrecoder", "qam256")))
        assertEquals(listOf(fact(FactKind.NR_LINK, "↑DFT-s-OFDM")), nrLink(leaf("transformPrecoder", "enabled"), leaf("mcs-Table", "qam256")))
        assertEquals(listOf(fact(FactKind.NR_LINK, "↑CP-OFDM")), nrLink(leaf("transformPrecoder", "disabled"), leaf("mcs-TableTransformPrecoder", "qam256")))
        assertEquals(listOf(fact(FactKind.NR_LINK, "↑256QAM")), nrLink(leaf("mcs-TableTransformPrecoder", "qam256")))
        // SA's RRC Setup reports its link like a reconfiguration.
        assertEquals(listOf(fact(FactKind.NR_LINK, "↑CP-OFDM")), facts(L3Layer.NR_RRC, "RRC Setup", uplink(leaf("transformPrecoder", "disabled")), facts = sim))
        // A configuration that sets none of these reports nothing.
        val none = physical(node("cqi-ReportConfig", leaf("nomPDSCH-RS-EPRE-Offset", "0")))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", none, facts = sim))
    }

    @Test
    fun whyThereIsNoFiveGAndOtherRareTurns() {
        // The UE network capability at LTE registration, from its bytes: octet 9 has EN-DC (0x10) and N1 mode (0x20).
        fun attach(vararg capability: Int) = node("EMM", leaf("epsAttachType", "1 (EPS attach)"), NasLte.ueNetworkCapability("ueNetworkCapability", capability.map { it.toByte() }.toByteArray()))
        fun asked(vararg capability: Int) = facts(L3Layer.LTE_EMM, "Attach Request", attach(*capability), uplink = true)
        assertEquals(listOf(fact(FactKind.REGISTRATION), fact(FactKind.NR_OFFERED, "NSA · SA")), asked(0xf0, 0xf0, 0xc0, 0x40, 0x19, 0x80, 0x30))
        assertEquals(listOf(fact(FactKind.REGISTRATION), fact(FactKind.NR_OFFERED, "NSA")), asked(0xf0, 0xf0, 0xc0, 0x40, 0x19, 0x00, 0x90))
        assertEquals(listOf(fact(FactKind.REGISTRATION), fact(FactKind.NR_NOT_OFFERED)), asked(0xf0, 0xf0, 0xc0, 0x40, 0x19, 0x00, 0x80))
        // An older UE's capability ends before that octet: no 5G either.
        assertEquals(listOf(fact(FactKind.REGISTRATION), fact(FactKind.NR_NOT_OFFERED)), asked(0xf0, 0xf0, 0xc0, 0x40, 0x19))
        // The network side: the subscription restricted from EN-DC (restrictDcnr).
        val kept = node("EMM", node("epsNetworkFeatureSupport", leaf("imsVoiceOverPs", "supported"), leaf("emergencyBearerServices", "supported"), leaf("restrictDcnr", "restricted")))
        assertEquals(listOf(fact(FactKind.VOLTE), fact(FactKind.EMERGENCY_IMS), fact(FactKind.NSA_RESTRICTED)), facts(L3Layer.LTE_EMM, "Attach Accept", kept))
        // Uplink Tx switching between carriers: set up for the cell, with the group's switching option where given.
        fun switching(vararg more: AsnNode) = node(
            "DL-DCCH-Message",
            node("masterCellGroup", node("spCellConfig", node("spCellConfigDedicated", node("uplinkConfig", node("uplinkTxSwitching-r16", node("setup", leaf("uplinkTxSwitchingCarrier-r16", "carrier1")))))), *more),
        )
        assertEquals(listOf(fact(FactKind.UL_TX_SWITCH_ON)), facts(L3Layer.NR_RRC, "RRC Reconfiguration", switching()))
        assertEquals(listOf(fact(FactKind.UL_TX_SWITCH_ON_AS, "switchedUL")), facts(L3Layer.NR_RRC, "RRC Reconfiguration", switching(leaf("uplinkTxSwitchingOption-r16", "switchedUL"))))
        // Location requested with reports, on LTE and on NR; TTI bundling (each uplink block sent four times).
        val where = node("DL-DCCH-Message", node("rrcConnectionReconfiguration-r8", node("otherConfig-r9", node("obtainLocationConfig-r11", leaf("obtainLocation-r11", "setup")))))
        assertEquals(listOf(fact(FactKind.LOCATION_ASKED)), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", where))
        val nrWhere = node("DL-DCCH-Message", node("otherConfig", leaf("obtainCommonLocation-r16", "true")))
        assertEquals(listOf(fact(FactKind.LOCATION_ASKED)), facts(L3Layer.NR_RRC, "RRC Reconfiguration", nrWhere))
        val bundled = node(
            "DL-DCCH-Message",
            node("rrcConnectionReconfiguration-r8", node("radioResourceConfigDedicated", node("mac-MainConfig", node("explicitValue", node("ul-SCH-Config", leaf("ttiBundling", "true")))))),
        )
        assertEquals(listOf(fact(FactKind.TTI_BUNDLING)), facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", bundled))
        // 2G and 3G pagings for this UE: by the identity it registered with, then by the one the network assigned.
        val sim = MessageFacts()
        val update = node("MM", leaf("locationUpdatingType", "0 (normal location updating)"), node("mobileIdentity", leaf("type", "TMSI"), leaf("tmsi", "5b3c3c4d")))
        assertEquals(listOf(fact(FactKind.TAU_NEW_AREA)), facts(L3Layer.GSM_MM, "Location Updating Request", update, facts = sim, uplink = true))
        fun paged(tmsi: String) = facts(L3Layer.GSM_RR, "Paging Request Type 1", node("RR", node("mobileIdentity1", leaf("type", "TMSI/P-TMSI"), leaf("tmsi", tmsi))), facts = sim)
        assertEquals(listOf(fact(FactKind.PAGED)), paged("5b3c3c4d"))
        assertEquals(emptyList<MessageFact>(), paged("c52b8c77"))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.GMM, "Routing Area Update Accept", node("GMM", node("allocatedPtmsi", leaf("type", "TMSI"), leaf("tmsi", "c52b8c77"))), facts = sim))
        assertEquals(listOf(fact(FactKind.PAGED)), paged("c52b8c77"))
        // 3G gives the identity as a bit string, plus the paging domain: CS means a call.
        val record = node("PCCH-Message", list("pagingRecordList", node("x", node("cn-Identity", leaf("cn-DomainIdentity", "cs-domain"), node("cn-pagedUE-Identity", leaf("tmsi-GSM-MAP", "'01011011001111000011110001001101'B"))))))
        assertEquals(listOf(fact(FactKind.PAGED_CS)), facts(L3Layer.UMTS_RRC, "Paging Type 1", record, facts = sim))
        // Another SIM's identities are not this one's.
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.UMTS_RRC, "Paging Type 1", record, sim = 0, facts = sim))
    }

    @Test
    fun whatElseAnNrCellGroupSaysOfTheLink() {
        val sim = MessageFacts()
        fun bwp(id: Int, location: Int, spacing: String) = node("x", leaf("bwp-Id", "$id"), node("bwp-Common", node("genericParameters", leaf("locationAndBandwidth", "$location"), leaf("subcarrierSpacing", spacing))))
        fun set(id: Int, kind: String, usage: String, vararg resources: Int) = node(
            "x", leaf("srs-ResourceSetId", "$id"), list("srs-ResourceIdList", *resources.map { leaf("x", "$it") }.toTypedArray()), node("resourceType", node(kind)), leaf("usage", usage),
        )
        fun resource(id: Int, ports: String) = node("x", leaf("srs-ResourceId", "$id"), leaf("nrofSRS-Ports", ports))
        fun srs(sets: List<AsnNode>, resources: List<AsnNode>) = node("uplinkConfig", list("uplinkBWP-ToAddModList", node("x", leaf("bwp-Id", "1"), node("bwp-Dedicated", node("srs-Config", node("setup", list("srs-ResourceSetToAddModList", *sets.toTypedArray()), list("srs-ResourceToAddModList", *resources.toTypedArray())))))))
        // Codebook ports: "two", an N1-N2 layout ("two-one-…" = four), or omitted.
        fun report(carrier: Int?, allowed: String, ports: String? = null) = node(
            "x", *listOfNotNull(carrier?.let { leaf("carrier", "$it") }).toTypedArray(),
            node(
                "codebookConfig",
                node(
                    "codebookType",
                    node(
                        "type1",
                        node(
                            "subType",
                            node(
                                "typeI-SinglePanel",
                                *listOfNotNull(
                                    when (ports) {
                                        null -> null
                                        "two" -> node("nrOfAntennaPorts", node("two", leaf("twoTX-CodebookSubsetRestriction", "'111111'B")))
                                        else -> node("nrOfAntennaPorts", node("moreThanTwo", node("n1-n2", leaf(ports, "'11111111'B"))))
                                    },
                                    leaf("typeI-SinglePanel-ri-Restriction", "'$allowed'B"),
                                ).toTypedArray(),
                            ),
                        ),
                    ),
                ),
            ),
        )
        fun reports(vararg items: AsnNode) = node("csi-MeasConfig", node("setup", list("csi-ReportConfigToAddModList", *items)))
        fun crs(width: String) = node("lte-CRS-ToMatchAround", node("setup", leaf("carrierFreqDL", "312"), leaf("carrierBandwidthDL", width)))
        fun secondary(index: Int, band: Int, vararg more: AsnNode) = node(
            "x", leaf("sCellIndex", "$index"),
            node("sCellConfigCommon", node("downlinkConfigCommon", node("frequencyInfoDL", list("frequencyBandList", leaf("x", "$band")), list("scs-SpecificCarrierList", node("x", leaf("subcarrierSpacing", "kHz30"), leaf("carrierBandwidth", "273")))))),
            *more,
        )
        fun sa(dedicated: AsnNode, vararg more: AsnNode) = node("DL-DCCH-Message", node("masterCellGroup", node("spCellConfig", dedicated), *more))
        // One message with everything: a 10 MHz LTE carrier inside the cell's band (DSS), four antennas sounded in turn
        // by one transmitter, two BWPs (106 and 52 PRBs at 15 kHz), rank ≤2 here and ≤4 on the n78 carrier.
        val all = sa(
            node(
                "spCellConfigDedicated",
                list("downlinkBWP-ToAddModList", bwp(1, 28875, "kHz15"), bwp(2, 14025, "kHz15")), leaf("firstActiveDownlinkBWP-Id", "1"),
                srs(listOf(set(0, "periodic", "codebook", 0), set(1, "periodic", "antennaSwitching", 1, 2, 3, 4)), (0..4).map { resource(it, "port1") }),
                reports(report(null, "00000011"), report(1, "00001111"), report(1, "00000011")),
                crs("n50"),
            ),
            list("sCellToAddModList", secondary(1, 78)),
        )
        assertEquals(
            listOf(
                fact(FactKind.NR_CA, "+n78 (100 MHz)"), fact(FactKind.NR_DSS, "10"), fact(FactKind.NR_SRS_SWITCHING, "1T4R"),
                fact(FactKind.NR_BWPS_FIRST, "1: 20 MHz · 2: 10 MHz", "1"), fact(FactKind.NR_RANK, "SpCell ≤2 · n78 ≤4"),
            ),
            facts(L3Layer.NR_RRC, "RRC Reconfiguration", all, facts = sim),
        )
        // Alone, the cell's own limit needs no carrier label; a single BWP is the usual case and is not reported.
        val plain = sa(node("spCellConfigDedicated", list("downlinkBWP-ToAddModList", bwp(1, 28875, "kHz15")), leaf("firstActiveDownlinkBWP-Id", "1"), reports(report(null, "00001111"))))
        assertEquals(listOf(fact(FactKind.NR_RANK, "≤4")), facts(L3Layer.NR_RRC, "RRC Reconfiguration", plain, facts = sim))
        // The bitmap is eight bits whatever the ports: a two-port codebook allows at most two layers whatever ranks it
        // enables (Telekom.de's n1: "two" with 00001111), a four-port one four; across a cell's reports, the highest.
        fun ranked(vararg items: AsnNode) = facts(L3Layer.NR_RRC, "RRC Reconfiguration", sa(node("spCellConfigDedicated", reports(*items))), facts = sim)
        assertEquals(listOf(fact(FactKind.NR_RANK, "≤2")), ranked(report(null, "00001111", "two")))
        assertEquals(listOf(fact(FactKind.NR_RANK, "≤1")), ranked(report(null, "00000001", "two")))
        assertEquals(listOf(fact(FactKind.NR_RANK, "≤4")), ranked(report(null, "00001111", "two-one-TypeI-SinglePanel-Restriction")))
        assertEquals(listOf(fact(FactKind.NR_RANK, "≤3")), ranked(report(null, "00001111", "two"), report(null, "00000100", "two-one-TypeI-SinglePanel-Restriction")))
        // SA's first reconfiguration names the cell's band via its carrier's measurement object; later messages of the
        // connection keep it, a new connection forgets it.
        val measured = node(
            "DL-DCCH-Message",
            node("masterCellGroup", node("spCellConfig", node("spCellConfigDedicated", leaf("servingCellMO", "2"), reports(report(null, "00001111", "two"))))),
            node("measConfig", list("measObjectToAddModList", node("x", leaf("measObjectId", "2"), node("measObject", node("measObjectNR", leaf("ssbFrequency", "154570")))))),
        )
        assertEquals(listOf(fact(FactKind.NR_RANK, "n28 ≤2")), facts(L3Layer.NR_RRC, "RRC Reconfiguration", measured, facts = sim))
        assertEquals(listOf(fact(FactKind.NR_RANK, "n28 ≤2")), ranked(report(null, "00001111", "two")))
        facts(L3Layer.NR_RRC, "RRC Setup Request", node("UL-CCCH-Message"), facts = sim)
        assertEquals(listOf(fact(FactKind.NR_RANK, "≤2")), ranked(report(null, "00001111", "two")))
        // Two transmitters over four antennas; aperiodic sets split the switching between them; periodic and aperiodic
        // sets are two paths to the same switching, not double; as many Tx as Rx is no switching.
        fun switching(sets: List<AsnNode>, resources: List<AsnNode>) = facts(L3Layer.NR_RRC, "RRC Reconfiguration", sa(node("spCellConfigDedicated", srs(sets, resources))), facts = sim)
        assertEquals(listOf(fact(FactKind.NR_SRS_SWITCHING, "2T4R")), switching(listOf(set(0, "periodic", "antennaSwitching", 0, 1)), listOf(resource(0, "ports2"), resource(1, "ports2"))))
        assertEquals(
            listOf(fact(FactKind.NR_SRS_SWITCHING, "1T4R")),
            switching(
                listOf(set(0, "aperiodic", "antennaSwitching", 0, 1), set(1, "aperiodic", "antennaSwitching", 2, 3), set(2, "periodic", "antennaSwitching", 4, 5, 6, 7)),
                (0..7).map { resource(it, "port1") },
            ),
        )
        assertEquals(emptyList<MessageFact>(), switching(listOf(set(0, "periodic", "antennaSwitching", 0)), listOf(resource(0, "ports2"))))
        // The EN-DC NR leg gives the same facts; its cell has its own index, and an SCell shared with LTE (DSS) says
        // so beside its width.
        val leg = node(
            "DL-DCCH-Message", node("rrcConnectionReconfiguration-r8"),
            node(
                "nr-Config-r15",
                node(
                    "setup",
                    node(
                        "secondaryCellGroup",
                        node("spCellConfig", leaf("servCellIndex", "16"), node("spCellConfigDedicated", reports(report(16, "00001111"), report(17, "00000011")))),
                        list("sCellToAddModList", secondary(17, 1, node("sCellConfigDedicated", crs("n100")))),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(fact(FactKind.NR_CA, "+n1 (100 MHz, DSS)"), fact(FactKind.NR_RANK, "SpCell ≤4 · n1 ≤2")),
            facts(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", leg, facts = sim),
        )
        // A cell's broadcast reports the sharing too.
        val sib1 = node("BCCH-DL-SCH-Message", node("sib1", node("servingCellConfigCommon", crs("n100"))))
        assertEquals(true, fact(FactKind.NR_DSS, "20") in facts(L3Layer.NR_RRC, "SIB1", sib1))
    }

    @Test
    fun nrBroadcastBlocksLoggedByThemselves() {
        // Snapdragon logs each SIB of an NR System Information as a separate message: the same facts as inside one.
        assertEquals(
            listOf(fact(FactKind.OWN_PRIORITY, "7")),
            facts(L3Layer.NR_RRC, "SIB2", node("SIB2", node("cellReselectionServingFreqInfo", leaf("cellReselectionPriority", "7")))),
        )
        val sib4 = node("SIB4", list("interFreqCarrierFreqList", node("x", leaf("dl-CarrierFreq", "641760"), list("frequencyBandList", node("x", leaf("freqBandIndicatorNR", "78"))), leaf("cellReselectionPriority", "6"))))
        assertEquals(listOf(fact(FactKind.NR_CARRIERS, "n78")), facts(L3Layer.NR_RRC, "SIB4", sib4))
        val sib5 = node("SIB5", list("carrierFreqListEUTRA", node("x", leaf("carrierFreq", "1300"), leaf("cellReselectionPriority", "5"))))
        assertEquals(listOf(fact(FactKind.LTE_CARRIERS, "B3")), facts(L3Layer.NR_RRC, "SIB5", sib5))
        // Inside a System Information they read the same.
        assertEquals(listOf(fact(FactKind.NR_CARRIERS, "n78")), facts(L3Layer.NR_RRC, "System Information", node("BCCH-DL-SCH-Message", node("sib4", *sib4.children.toTypedArray()))))
        // A real SIB4 logged alone: 156510 in n28 at priority 5, 628800 in both n77 and n78 at priority 7.
        val decoder = MessageDecoder { java.io.File("src/main/assets", it).inputStream() }
        val bytes = "0a2120131af081b40205ea8a6a8848133080613213500117aa29b8".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val logged = L3Message(1, 0, 1, L3Layer.NR_RRC, false, "BCCH-DL-SCH", "SIB4", null, 598, 372750, bytes, "SIB4")
        assertEquals(listOf(fact(FactKind.NR_CARRIERS, "n77/n78 › n28")), MessageFacts().of(logged) { decoder.decode(it) })
        // LTE's SIB24 lists further bands of a channel the same way.
        val sib24 = node(
            "BCCH-DL-SCH-Message",
            list(
                "sib-TypeAndInfo",
                node(
                    "x",
                    node(
                        "sib24-v1530",
                        list(
                            "carrierFreqListNR-r15",
                            node("x", leaf("carrierFreq-r15", "628800"), list("multiBandInfoList-r15", leaf("x", "77"), leaf("x", "78")), leaf("cellReselectionPriority-r15", "7")),
                            node("x", leaf("carrierFreq-r15", "156510"), list("multiBandInfoList-r15", leaf("x", "28")), leaf("cellReselectionPriority-r15", "5")),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(listOf(fact(FactKind.NR_SA, "n77/n78 › n28")), facts(L3Layer.LTE_RRC, "System Information", sib24))
    }

    @Test
    fun aBroadcastSaysMoreOfTheCell() {
        // NR SIB1 as Telekom.de's n78 sends it: full NCI (no gNB ID length), TDD slots, SSB power, RedCap.
        val sib1 = node(
            "BCCH-DL-SCH-Message",
            node(
                "sib1",
                node(
                    "cellAccessRelatedInfo",
                    list(
                        "plmn-IdentityInfoList",
                        node("x", list("plmn-IdentityList", node("x", digits("mcc", "262"), digits("mnc", "01"))), leaf("trackingAreaCode", "007929 (24 bits)"), leaf("cellIdentity", "4f2e31b080 (36 bits)")),
                    ),
                ),
                node(
                    "servingCellConfigCommon",
                    node("downlinkConfigCommon", node("frequencyInfoDL", list("frequencyBandList", node("x", leaf("freqBandIndicatorNR", "78"))), list("scs-SpecificCarrierList", node("x", leaf("subcarrierSpacing", "kHz30"), leaf("carrierBandwidth", "245"))))),
                    node(
                        "tdd-UL-DL-ConfigurationCommon", leaf("referenceSubcarrierSpacing", "kHz30"),
                        node("pattern1", leaf("dl-UL-TransmissionPeriodicity", "ms2p5"), leaf("nrofDownlinkSlots", "3"), leaf("nrofDownlinkSymbols", "10"), leaf("nrofUplinkSlots", "1"), leaf("nrofUplinkSymbols", "2")),
                    ),
                    leaf("ss-PBCH-BlockPower", "18"),
                ),
                node("redCap-ConfigCommon-r17", node("cellBarredRedCap-r17")),
            ),
        )
        assertEquals(
            listOf(fact(FactKind.CELL, "262-01 · n78 · NCI 21254839048 · 90 MHz · TAC 31017"), fact(FactKind.TDD_PATTERN, "DDDSU"), fact(FactKind.REFERENCE_POWER, "18"), fact(FactKind.REDCAP)),
            facts(L3Layer.NR_RRC, "SIB1", sib1),
        )
        // LTE: the bandwidth in the MIB; reference signal power and the serving carrier's priority in the later blocks.
        assertEquals(listOf(fact(FactKind.CELL, "20 MHz")), facts(L3Layer.LTE_RRC, "Master Information Block", node("BCCH-BCH-Message", leaf("dl-Bandwidth", "n100"))))
        assertEquals(listOf(fact(FactKind.CELL, "15 MHz")), facts(L3Layer.LTE_RRC, "Master Information Block", node("LTE MIB Message", leaf("DL Bandwidth", "15 MHz"))))
        // More broadcast facts: LTE-M beside the bandwidth; in SIB1 a CSG cell, the minimum camping level, the UE's
        // max Tx power and the LTE TDD frame; in SIB2 the high-speed RACH flag.
        val narrow = node("BCCH-BCH-Message", leaf("dl-Bandwidth", "n100"), leaf("schedulingInfoSIB1-BR-r13", "7"))
        assertEquals(listOf(fact(FactKind.CELL, "20 MHz"), fact(FactKind.LTE_M)), facts(L3Layer.LTE_RRC, "Master Information Block", narrow))
        val camp = node(
            "BCCH-DL-SCH-Message",
            node(
                "systemInformationBlockType1", node("cellAccessRelatedInfo", leaf("csg-Indication", "true")), node("cellSelectionInfo", leaf("q-RxLevMin", "-64")),
                leaf("p-Max", "23"), node("tdd-Config", leaf("subframeAssignment", "sa2"), leaf("specialSubframePatterns", "ssp7")),
            ),
        )
        assertEquals(
            listOf(fact(FactKind.CLOSED_CELL), fact(FactKind.CAMP_LEVEL, "−128"), fact(FactKind.CELL_UPLINK_POWER, "23"), fact(FactKind.TDD_PATTERN, "DSUDDDSUDD")),
            facts(L3Layer.LTE_RRC, "System Information Block Type 1", camp).filter { it.kind != FactKind.CELL },
        )
        // IMS emergency deep in SIB1's extensions, as a vodafone.de cell sends it: for limited service, and eCall.
        val emergency = node(
            "BCCH-DL-SCH-Message",
            node(
                "systemInformationBlockType1",
                node("cellAccessRelatedInfo", leaf("cellBarred", "notBarred")),
                node(
                    "nonCriticalExtension",
                    node("lateNonCriticalExtension", node("nonCriticalExtension", node("nonCriticalExtension", leaf("ims-EmergencySupport-r9", "true")))),
                    node("nonCriticalExtension", node("nonCriticalExtension", leaf("eCallOverIMS-Support-r14", "true"))),
                ),
            ),
        )
        assertEquals(
            listOf(fact(FactKind.EMERGENCY_IMS_LIMITED), fact(FactKind.ECALL_IMS)),
            facts(L3Layer.LTE_RRC, "System Information Block Type 1", emergency).filter { it.kind != FactKind.CELL },
        )
        assertEquals(
            listOf(fact(FactKind.EMERGENCY_IMS_LIMITED), fact(FactKind.ECALL_IMS)),
            facts(L3Layer.NR_RRC, "SIB1", node("BCCH-DL-SCH-Message", node("sib1", leaf("ims-EmergencySupport", "true"), leaf("eCallOverIMS-Support", "true")))).filter { it.kind != FactKind.CELL },
        )
        val railway = node("BCCH-DL-SCH-Message", node("sib2", node("prach-Config", node("prach-ConfigInfo", leaf("highSpeedFlag", "true")))))
        assertEquals(listOf(fact(FactKind.HIGH_SPEED)), facts(L3Layer.LTE_RRC, "System Information", railway))
        val nrCamp = node(
            "BCCH-DL-SCH-Message",
            node("sib1", node("cellSelectionInfo", leaf("q-RxLevMin", "-62")), node("servingCellConfigCommon", node("uplinkConfigCommon", node("frequencyInfoUL", leaf("p-Max", "26"))))),
        )
        assertEquals(
            listOf(fact(FactKind.CAMP_LEVEL, "−124"), fact(FactKind.CELL_UPLINK_POWER, "26")),
            facts(L3Layer.NR_RRC, "SIB1", nrCamp).filter { it.kind != FactKind.CELL },
        )
        val blocks = node(
            "BCCH-DL-SCH-Message",
            list(
                "sib-TypeAndInfo",
                node("x", node("sib2", node("radioResourceConfigCommon", node("pdsch-ConfigCommon", leaf("referenceSignalPower", "18"), leaf("p-b", "1"))))),
                node("x", node("sib3", node("cellReselectionServingFreqInfo", leaf("cellReselectionPriority", "5")))),
            ),
        )
        assertEquals(listOf(fact(FactKind.REFERENCE_POWER, "18"), fact(FactKind.OWN_PRIORITY, "5")), facts(L3Layer.LTE_RRC, "System Information", blocks))
        // Priorities handed over in a release apply for a limited time.
        val release = node(
            "DL-DCCH-Message",
            node("idleModeMobilityControlInfo", list("freqPriorityListEUTRA", node("x", leaf("carrierFreq", "2850"), leaf("cellReselectionPriority", "6")), node("x", leaf("carrierFreq", "1300"), leaf("cellReselectionPriority", "5"))), leaf("t320", "min180")),
        )
        assertEquals(listOf(fact(FactKind.PRIORITIES, "B7 › B3"), fact(FactKind.PRIORITIES_FOR, "180")), facts(L3Layer.LTE_RRC, "RRC Connection Release", release))
    }

    @Test
    fun aShortMessageOverLteOr5gNasSaysWhomItIsFor() {
        fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val submit = "39 01 18  00 19 00 06 91 2143658709  0d 010f038188f8000004d4f29c0e"
        assertEquals(listOf(fact(FactKind.SMS_TO, "888")), facts(L3Layer.LTE_EMM, "Uplink NAS Transport", Nas.lte(bytes("07 63 1b $submit"), uplink = true)!!, uplink = true))
        assertEquals(
            listOf(fact(FactKind.SMS_FAILED, "short message transfer rejected")),
            facts(L3Layer.LTE_EMM, "Downlink NAS Transport", Nas.lte(bytes("07 62 07 b9 01 04 05 19 01 15"), uplink = false)!!),
        )
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.LTE_EMM, "Downlink NAS Transport", Nas.lte(bytes("07 62 02 b9 04"), uplink = false)!!))
        assertEquals(listOf(fact(FactKind.SMS_TO, "888")), facts(L3Layer.NR_MM, "UL NAS Transport", NasNr.decode(bytes("7e 00 67 02 00 1b $submit"))!!, uplink = true))
    }

    @Test
    fun aShortMessageSaysWhomItIsForAndFrom() {
        fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun sms(relay: String, unit: String) =
            facts(L3Layer.SMS, "CP-Data", node("SMS", node("cpUserData", leaf("rpMessageType", relay), SmsTpdu.decode("tpdu", bytes(unit), relay.startsWith("0"), error = false))))
        // A Pixel's voicemail activation as logged: submitted to the short number 73240.
        assertEquals(listOf(fact(FactKind.SMS_TO, "73240")), sms("0 (RP-DATA, MS to network)", "410105813742f00004380605040a33000041637469766174653a70763d31"))
        // Delivered: from a number, from an alphanumeric name; a delivery report.
        assertEquals(listOf(fact(FactKind.SMS_FROM, "+49171076000")), sms("1 (RP-DATA, network to MS)", "040b919471016700f000006211121121334002c834"))
        assertEquals(listOf(fact(FactKind.SMS_FROM, "Telekom")), sms("1 (RP-DATA, network to MS)", "040dd0d432bbbc7eb70100006211121121334002c834"))
        assertEquals(listOf(fact(FactKind.SMS_REPORT)), sms("1 (RP-DATA, network to MS)", "06010b919471016700f0"))
        assertEquals(listOf(fact(FactKind.SMS_ACK)), sms("3 (RP-ACK, network to MS)", "01ff0062111211213340"))
        // Any other TPDU type yields just the direction.
        assertEquals(listOf(fact(FactKind.SMS_OUT)), sms("0 (RP-DATA, MS to network)", "00"))
    }

    @Test
    fun aPagingForThisPhoneIsToldFromTheOthers() {
        // The event tracker's own test messages, decoded through the app's schema.
        val decoder = MessageDecoder { java.io.File("src/main/assets", it).inputStream() }
        val sim = MessageFacts()
        fun lte(channel: String, hex: String): List<MessageFact> {
            val pdu = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            return sim.of(L3.lteRrcMessage(1, 0, 1, channel, pdu, 51, 1500)) { decoder.decode(it) }
        }
        // Until the UE has identified itself, nothing is known to be its own.
        assertEquals(emptyList<MessageFact>(), lte("PCCH", "408550a0b0c0d0120102030480"))
        lte("UL-CCCH", "412010203044")
        assertEquals(emptyList<MessageFact>(), lte("PCCH", "400550a0b0c0d0"))
        assertEquals(listOf(fact(FactKind.PAGED_CS)), lte("PCCH", "408550a0b0c0d0120102030480"))
        // A paging that only announces a system information change.
        val changed = node("PCCH-Message", node("paging", leaf("systemInfoModification", "true")))
        assertEquals(listOf(fact(FactKind.SYSTEM_INFO_CHANGES)), facts(L3Layer.LTE_RRC, "Paging", changed))
        // 5G: the service request's 5G-S-TMSI (set 1, pointer 2, TMSI c602f1c7); a paging carries all 48 bits.
        val nr = MessageFacts()
        val request = node("5GMM", leaf("messageType", "0x4c"), leaf("serviceType", "1 (data)"), node("sTmsi", leaf("type", "5G-S-TMSI"), leaf("amfSetId", "1"), leaf("amfPointer", "2"), leaf("tmsi", "c602f1c7")))
        assertEquals(listOf(fact(FactKind.CAUSE_DATA)), facts(L3Layer.NR_MM, "Service Request", request, facts = nr, uplink = true))
        fun paging(identity: String) = node("PCCH-Message", list("pagingRecordList", node("x", node("ue-Identity", leaf("ng-5G-S-TMSI", "$identity (48 bits)")))))
        assertEquals(listOf(fact(FactKind.PAGED)), facts(L3Layer.NR_RRC, "Paging", paging("0042c602f1c7"), facts = nr))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.NR_RRC, "Paging", paging("0042c602f1c8"), facts = nr))
    }

    @Test
    fun aDropNamesTheCellLost() {
        val sim = MessageFacts()
        fun lte(name: String, channel: String, tree: AsnNode, arfcn: Int?, pci: Int?) = sim.of(L3Message(1, 0, 1, L3Layer.LTE_RRC, true, channel, name, null, pci, arfcn, ByteArray(0))) { tree }
        fun lost(pci: Int) = lte("RRC Connection Reestablishment Request", "UL-CCCH", node("UL-CCCH-Message", node("ue-Identity", leaf("physCellId", "$pci")), leaf("reestablishmentCause", "handoverFailure")), 1300, 9)
        fun answered(arfcn: Int, pci: Int) = lte("RRC Connection Reconfiguration Complete", "UL-DCCH", node("UL-DCCH-Message"), arfcn, pci)
        // The carrier is that of the cell's own messages, even with the failed target's in between; else only the PCI is known.
        answered(6400, 40)
        answered(1300, 37)
        val told = lost(40)
        assertEquals(listOf(fact(FactKind.DROP_HANDOVER), fact(FactKind.LOST_CELL, "B20 · PCI 40")), told)
        assertEquals(listOf("LTE(6400/40) PCI 40"), cells(told))
        assertEquals(fact(FactKind.LOST_CELL, "PCI 77"), lost(77).last())
        // The 5G leg's own level when it failed.
        val values = node("measResult", node("cellResults", node("resultsSSB-Cell", leaf("rsrp", "51"), leaf("rsrq", "63"))))
        val failure = node("UL-DCCH-Message", leaf("failureType-r15", "randomAccessProblem"), list("measResultPerMOList", node("x", leaf("ssbFrequency", "372750"), node("measResultServingCell", leaf("physCellId", "214"), values))))
        assertEquals(listOf(fact(FactKind.NR_LOST_RACH), fact(FactKind.LOST_LEVEL, "n3 · PCI 214 · −106 dBm −12 dB")), facts(L3Layer.LTE_RRC, "SCG Failure Information NR", failure, uplink = true))
        // A stored drop's strongest neighbour, on any carrier; the count of logged measurements.
        fun heard(pci: Int, level: Int) = node("x", leaf("physCellId", "$pci"), node("measResult", leaf("rsrpResult", "$level")))
        val report = node(
            "UL-DCCH-Message",
            node(
                "rlf-Report-r9", node("measResultLastServCell-r9", leaf("rsrpResult-r9", "23")),
                node(
                    "measResultNeighCells-r9",
                    list("measResultListEUTRA-r9", node("x", leaf("carrierFreq-r9", "6200"), list("measResultList-r9", heard(438, 34))), node("x", leaf("carrierFreq-r9", "65535"), list("measResultList-r9", heard(5, 46), heard(6, 40)))),
                ),
                list("measResultListEUTRA-v9e0", node("x"), node("x", leaf("carrierFreq-v9e0", "66786"))),
            ),
            list("logMeasInfoList-r10", node("x"), node("x")),
        )
        assertEquals(
            listOf(fact(FactKind.REPORT_DROP, "−118 dBm"), fact(FactKind.REPORT_NEIGHBOUR, "B66 · PCI 5 −95 dBm"), fact(FactKind.REPORT_LOGGED, "2")),
            facts(L3Layer.LTE_RRC, "UE Information Response", report, uplink = true),
        )
        // A report nobody asks for is announced with every answer: said once, and again on the next connection.
        val phone = MessageFacts()
        val waiting = node("UL-DCCH-Message", leaf("rlf-InfoAvailable-r16", "true"))
        fun complete(name: String) = facts(L3Layer.NR_RRC, name, waiting, facts = phone, uplink = true)
        assertEquals(listOf(fact(FactKind.REPORT_WAITING_DROP)), complete("RRC Setup Complete"))
        assertEquals(emptyList<MessageFact>(), complete("RRC Reconfiguration Complete"))
        assertEquals(listOf(fact(FactKind.REPORT_WAITING_DROP)), complete("RRC Setup Complete"))
    }

    @Test
    fun aCellsFurtherBandsNetworksAndLimits() {
        // One carrier in several bands: 64 stands for a band past it, named in the later list.
        val sib1 = node(
            "systemInformationBlockType1", node("cellAccessRelatedInfo"), leaf("freqBandIndicator", "4"), list("multiBandInfoList", leaf("x", "10"), leaf("x", "64"), leaf("x", "4")),
            node("nonCriticalExtension", list("multiBandInfoList-v9e0", node("x"), node("x", leaf("freqBandIndicator-v9e0", "66")), node("x"))),
        )
        assertEquals(listOf(fact(FactKind.CELL, "B4"), fact(FactKind.ALSO_BANDS, "B10/B66")), facts(L3Layer.LTE_RRC, "System Information Block Type 1", node("BCCH-DL-SCH-Message", sib1)))
        val past = node("systemInformationBlockType1", node("cellAccessRelatedInfo"), leaf("freqBandIndicator", "64"), node("nonCriticalExtension", leaf("freqBandIndicator-v9e0", "71")))
        assertEquals(listOf(fact(FactKind.CELL, "B71")), facts(L3Layer.LTE_RRC, "System Information Block Type 1", node("BCCH-DL-SCH-Message", past)))
        val nr = node("sib1", node("frequencyInfoDL-SIB", list("frequencyBandList", node("x", leaf("freqBandIndicatorNR", "41")), node("x", leaf("freqBandIndicatorNR", "90")))), leaf("cellBarredNTN-r17", "notBarred"))
        assertEquals(listOf(fact(FactKind.ALSO_BANDS, "n90"), fact(FactKind.SATELLITE)), facts(L3Layer.NR_RRC, "SIB1", node("BCCH-DL-SCH-Message", nr)).filter { it.kind != FactKind.CELL })
        assertEquals(listOf(fact(FactKind.SATELLITE)), facts(L3Layer.NR_RRC, "SIB19", node("SIB19")))
        // Private networks: one of its own by NID, a closed group of cells in a public one.
        val own = node("snpn-r16", node("plmn-Identity-r16", digits("mcc", "999"), digits("mnc", "01")), list("nid-List-r16", leaf("x", "00000abcdef (44 bits)")))
        val group = node("pni-npn-r16", node("plmn-Identity-r16", digits("mcc", "001"), digits("mnc", "01")), list("cag-IdentityList-r16", node("x", leaf("cag-Identity-r16", "00000011 (32 bits)"))))
        val private = node("sib1", list("npn-IdentityInfoList-r16", node("x", list("npn-IdentityList-r16", node("x", own), node("x", group)))))
        assertEquals(
            listOf(fact(FactKind.PRIVATE_NETWORK, "999-01 · NID 00000ABCDEF, 001-01 · CAG 00000011")),
            facts(L3Layer.NR_RRC, "SIB1", node("BCCH-DL-SCH-Message", private)).filter { it.kind != FactKind.CELL },
        )
        // A shared cell that limits one of its networks.
        val sim = MessageFacts()
        val networks = list("plmn-IdentityList", node("x", node("plmn-Identity", digits("mcc", "440"), digits("mnc", "10"))), node("x", node("plmn-Identity", digits("mnc", "93"))))
        facts(L3Layer.LTE_RRC, "System Information Block Type 1", node("BCCH-DL-SCH-Message", node("systemInformationBlockType1", node("cellAccessRelatedInfo", networks))), facts = sim)
        val limits = node("ac-BarringInfo-r12", leaf("ac-BarringForEmergency-r12", "false"), node("ac-BarringForMO-Signalling-r12", leaf("ac-BarringFactor", "p10")), node("ac-BarringForMO-Data-r12", leaf("ac-BarringFactor", "p95")))
        assertEquals(
            listOf(fact(FactKind.BARRING_DATA, "440-93 · 95"), fact(FactKind.BARRING_SIGNALLING, "440-93 · 10")),
            facts(L3Layer.LTE_RRC, "System Information", node("BCCH-DL-SCH-Message", node("sib2", list("ac-BarringPerPLMN-List-r12", node("x", leaf("plmn-IdentityIndex-r12", "2"), limits)))), facts = sim),
        )
        // The phone's own change, on LTE and 5G.
        assertEquals(
            listOf(fact(FactKind.TAU_NEW_AREA), fact(FactKind.CAPS_CHANGED)),
            facts(L3Layer.LTE_EMM, "Tracking Area Update Request", node("EMM", leaf("epsUpdateType", "0 (TA updating)"), leaf("ueRadioCapabilityInformationUpdateNeeded", "1")), uplink = true),
        )
        val changed = node("5GMM", leaf("messageType", "0x41"), leaf("registrationType", "2 (mobility registration updating)"), node("updateType", leaf("ngRanRadioCapabilityUpdate", "needed")))
        assertEquals(listOf(fact(FactKind.TAU_NEW_AREA), fact(FactKind.CAPS_CHANGED)), facts(L3Layer.NR_MM, "Registration Request", changed, uplink = true))
    }

    @Test
    fun positioningUssdAndWhatACallIsGiven() {
        // LPP by itself and inside NAS: asked for a place, answered with one or with measurements for the network to work it out.
        val place = node("ellipsoidPoint", leaf("latitudeSign", "north"), leaf("degreesLatitude", "4194304"), leaf("degreesLongitude", "4194304"))
        fun answer(vararg fields: AsnNode) = node("LPP-Message", node("provideLocationInformation", *fields))
        assertEquals(listOf(fact(FactKind.LOCATION_ASKED)), facts(L3Layer.LPP, "Request Location Information", node("LPP-Message")))
        assertEquals(listOf(fact(FactKind.POSITION_SENT_AT, "45.00000° N, 90.00000° E")), facts(L3Layer.LPP, "Provide Location Information", answer(node("locationEstimate", place)), uplink = true))
        assertEquals(listOf(fact(FactKind.POSITION_MEASURED)), facts(L3Layer.LPP, "Provide Location Information", answer(node("ecid-ProvideLocationInformation")), uplink = true))
        val nas = node("EMM", leaf("genericMessageContainerType", "1 (LPP)"), node("genericMessageContainer", node("requestLocationInformation")))
        assertEquals(listOf(fact(FactKind.LOCATION_ASKED)), facts(L3Layer.LTE_EMM, "Downlink Generic NAS Transport", nas))
        // SUPL: the server's request, and the phone's position under ULP's names; the server's own is not the phone's.
        assertEquals(listOf(fact(FactKind.LOCATION_ASKED)), facts(L3Layer.ULP, "SUPL INIT", node("ULP-PDU")))
        val estimate = node("ULP-PDU", node("positionEstimate", leaf("latitudeSign", "south"), leaf("latitude", "4194304"), leaf("longitude", "-4194304")))
        assertEquals(listOf(fact(FactKind.POSITION_SENT_AT, "45.00000° S, 90.00000° W")), facts(L3Layer.ULP, "SUPL POS INIT", estimate, uplink = true))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.ULP, "SUPL END", estimate))
        // USSD on 2G and 3G: process request (operation 59) with "*100#", in the GSM alphabet, and an answer in UCS-2.
        fun facility(hex: String, name: String = "SS Register", layer: L3Layer = L3Layer.SS) = facts(layer, name, node("SS", leaf("facility", hex)))
        assertEquals(listOf(fact(FactKind.USSD, "*100#")), facility("a112" + "020101" + "02013b" + "300a" + "04010f" + "0405" + "aa180c3602"))
        assertEquals(listOf(fact(FactKind.USSD, "5 €")), facility("a216" + "020101" + "3011" + "02013b" + "300c" + "040148" + "0406" + "0035002020ac" + "0500", name = "SS Release Complete"))
        // A caller's name beside an incoming call: 24.080's nameIndicator.
        assertEquals(listOf(fact(FactKind.CALLER_NAME, "Test 123")), facility("a120" + "020100" + "020110" + "3018" + "810119" + "b413" + "a011" + "a00f" + "80010f" + "810108" + "8207" + "d4f29c0e8ac966", name = "Facility", layer = L3Layer.GSM_CC).take(1))
        assertEquals(emptyList<MessageFact>(), facility("a10e0201000201103006810128840107", name = "Facility", layer = L3Layer.GSM_CC))
        // A call's bearer with its rate, on LTE and 5G; a default bearer has none.
        val bearer = node("ESM", node("epsQos", leaf("qci", "1"), leaf("gbrUplink", "53 Kbps"), leaf("gbrDownlink", "53 Kbps")))
        assertEquals(listOf(fact(FactKind.VOICE_BEARER), fact(FactKind.GUARANTEED, "53 Kbps", "53 Kbps")), facts(L3Layer.LTE_ESM, "Activate Dedicated EPS Bearer Context Request", bearer))
        val free = node("ESM", node("newEpsQos", leaf("qci", "9"), leaf("gbrUplink", "0 Kbps"), leaf("gbrDownlink", "0 Kbps")))
        assertEquals(listOf(fact(FactKind.BEARER_QCI, "9")), facts(L3Layer.LTE_ESM, "Modify EPS Bearer Context Request", free))
        // EVS with the widest audio band agreed; why a call was given up.
        fun sip(text: String) = MessageFacts().of(L3Message(1, 0, 1, L3Layer.SIP, false, null, "SIP", null, null, null, text.toByteArray())) { null }
        fun evs(more: String) = sip("SIP/2.0 200 OK\r\nCSeq: 1 INVITE\r\n\r\nm=audio 6000 RTP/AVP 126\r\na=rtpmap:126 EVS/16000/1\r\n$more").last()
        assertEquals(fact(FactKind.CODEC_HD, "EVS SWB"), evs("a=fmtp:126 br=5.9-24.4;bw=nb-swb;max-red=0\r\n"))
        assertEquals(fact(FactKind.CODEC_HD, "EVS"), evs("a=fmtp:126 br=5.9-24.4\r\n"))
        assertEquals(listOf(fact(FactKind.CALL_CANCEL_REASON, "Call completed elsewhere")), sip("CANCEL sip:a SIP/2.0\r\nCSeq: 1 CANCEL\r\nReason: SIP;cause=200;text=\"Call completed elsewhere\"\r\n"))
    }

    @Test
    fun aDropSaysHowItEnded() {
        val nothing = node("DL-CCCH-Message")
        assertEquals(listOf(fact(FactKind.REESTABLISHED)), facts(L3Layer.LTE_RRC, "RRC Connection Reestablishment", nothing))
        assertEquals(listOf(fact(FactKind.REESTABLISH_REJECTED)), facts(L3Layer.LTE_RRC, "RRC Connection Reestablishment Reject", nothing))
        assertEquals(listOf(fact(FactKind.REESTABLISHED)), facts(L3Layer.NR_RRC, "RRC Reestablishment", nothing))
        assertEquals(listOf(fact(FactKind.SECURITY_FAILED)), facts(L3Layer.LTE_RRC, "Security Mode Failure", nothing, uplink = true))
        // 5G hands the UE to LTE: the embedded LTE reconfiguration names the cell; for a call it says so.
        val toLte = node(
            "DL-DCCH-Message",
            leaf("targetRAT-Type", "eutra"),
            node("targetRAT-MessageContainer", node("mobilityControlInfo", leaf("targetPhysCellId", "123"), node("carrierFreq", leaf("dl-CarrierFreq", "1300")))),
            leaf("voiceFallbackIndication-r16", "true"),
        )
        assertEquals(listOf(fact(FactKind.EPS_FALLBACK), fact(FactKind.HANDOVER, "B3 · PCI 123")), facts(L3Layer.NR_RRC, "Mobility From NR Command", toLte))
        assertEquals(listOf(fact(FactKind.HANDOVER, "LTE")), facts(L3Layer.NR_RRC, "Mobility From NR Command", node("DL-DCCH-Message", leaf("targetRAT-Type", "eutra"), leaf("targetRAT-MessageContainer", "22"))))
        assertEquals(listOf(fact(FactKind.EPS_FALLBACK)), facts(L3Layer.NR_RRC, "RRC Release", node("DL-DCCH-Message", leaf("voiceFallbackIndication-r16", "true"))))
    }

    @Test
    fun aPublicWarningIsReadOnceAllItsPartsAreSeen() {
        fun written(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        // CB data: the number of pages, each 82 octets filled with carriage returns, then how many are used.
        fun page(content: ByteArray, fill: ByteArray): ByteArray = generateSequence { fill.asList() }.flatten().take(82 - content.size).toList().let { content + it.toByteArray() } + content.size.toByte()
        val warning = "Bandymas: įjungtos sirenos. Just a test!"
        val whole = byteArrayOf(2) + page(warning.take(20).toByteArray(Charsets.UTF_16BE), byteArrayOf(0, 13)) + page(warning.drop(20).toByteArray(Charsets.UTF_16BE), byteArrayOf(0, 13))
        fun part(number: Int, from: Int, to: Int, coding: String? = null, identifier: Int = 4371, serial: Int = 0x4060) = node(
            "BCCH-DL-SCH-Message",
            node(
                "sib12-v920", leaf("messageIdentifier-r9", bits(identifier.toLong(), 16)), leaf("serialNumber-r9", bits(serial.toLong(), 16)),
                leaf("warningMessageSegmentType-r9", if (to == whole.size) "lastSegment" else "notLastSegment"), leaf("warningMessageSegmentNumber-r9", "$number"),
                leaf("warningMessageSegment-r9", written(whole.copyOfRange(from, to))), *listOfNotNull(coding?.let { leaf("dataCodingScheme-r9", it) }).toTypedArray(),
            ),
        )
        val sim = MessageFacts()
        fun heard(tree: AsnNode) = facts(L3Layer.LTE_RRC, "System Information", tree, facts = sim)
        // The log begins in the middle; the first part, with the alphabet, completes the text, and later repeats keep it.
        assertEquals(listOf(fact(FactKind.PUBLIC_WARNING_PART, "extreme alert", "2")), heard(part(1, 60, 120)))
        assertEquals(listOf(fact(FactKind.PUBLIC_WARNING_PART, "extreme alert", "3")), heard(part(2, 120, whole.size)))
        assertEquals(listOf(fact(FactKind.PUBLIC_WARNING_TEXT, "extreme alert", warning)), heard(part(0, 0, 60, coding = "59")))
        assertEquals(listOf(fact(FactKind.PUBLIC_WARNING_TEXT, "extreme alert", warning)), heard(part(1, 60, 120)))
        // A new serial number is another text.
        assertEquals(listOf(fact(FactKind.PUBLIC_WARNING_PART, "extreme alert", "2")), heard(part(1, 60, 120, serial = 0x4070)))
        // The GSM alphabet, 5G's block, and ETWS's short notification of the kind alone.
        assertEquals("Test 123", PublicWarnings.text(byteArrayOf(1) + page(hex("d4f29c0e8ac966"), byteArrayOf(13)), 0x01))
        val nr = node(
            "SIB8", leaf("messageIdentifier", bits(4380, 16)), leaf("serialNumber", bits(1, 16)), leaf("warningMessageSegmentType", "lastSegment"), leaf("warningMessageSegmentNumber", "0"),
            leaf("warningMessageSegment", written(whole)), leaf("dataCodingScheme", "48"),
        )
        assertEquals(listOf(fact(FactKind.PUBLIC_WARNING_TEXT, "test", warning)), facts(L3Layer.NR_RRC, "SIB8", nr))
        assertEquals(listOf(fact(FactKind.PUBLIC_WARNING, "tsunami")), facts(L3Layer.LTE_RRC, "System Information", node("BCCH-DL-SCH-Message", node("sib10", leaf("warningType", "0380")))))
        // An anonymous copy zeroes the text.
        val zeroed = node("SIB8", leaf("messageIdentifier", bits(0, 16)), leaf("warningMessageSegmentNumber", "0"), leaf("warningMessageSegment", "0000"), leaf("dataCodingScheme", "00"))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.NR_RRC, "SIB8", zeroed))
    }

    @Test
    fun thePhoneGivesItselfAway() {
        // A position in a measurement report: 23 and 24 bits of latitude and longitude.
        fun report(latitude: String, longitude: String) = node(
            "UL-DCCH-Message",
            node(
                "measResults", leaf("measId", "1"),
                node("locationInfo-r10", node("locationCoordinates-r10", node("ellipsoidPointWithAltitude-r10", leaf("latitudeSign", "south"), leaf("degreesLatitude", latitude), leaf("degreesLongitude", longitude), leaf("altitude", "91")))),
            ),
        )
        fun sent(tree: AsnNode) = facts(L3Layer.LTE_RRC, "Measurement Report", tree, uplink = true)
        assertEquals(listOf(fact(FactKind.POSITION_SENT_AT, "45.00000° S, 90.00000° E")), sent(report("4194304", "4194304")))
        // Zeroed in an anonymous copy; a fix's time without a place.
        assertEquals(listOf(fact(FactKind.POSITION_SENT)), sent(report("0", "-8388608")))
        assertEquals(emptyList<MessageFact>(), sent(node("UL-DCCH-Message", node("measResults", leaf("measId", "1"), node("locationInfo-r10", leaf("gnss-TOD-msec-r10", "2282153"))))))
        // In an IMS registration, as a GML point.
        fun register(point: String) = "REGISTER sip:ims.example.org SIP/2.0\r\nCSeq: 3 REGISTER\r\nContent-Type: application/pidf+xml\r\n\r\n<gs:Circle><gml:pos>$point</gml:pos></gs:Circle>\r\n"
        fun registered(point: String) = MessageFacts().of(L3Message(1, 0, 1, L3Layer.SIP, true, null, "REGISTER", null, null, null, register(point).toByteArray())) { null }
        assertEquals(listOf(fact(FactKind.IMS_REGISTER), fact(FactKind.POSITION_SENT_AT, "45.12346° N, 90.50000° W")), registered("45.123456 -90.5"))
        assertEquals(listOf(fact(FactKind.IMS_REGISTER)), registered("0.0 0.0"))
        // Identities given when asked; a first message with the IMSI itself is never ciphered.
        fun answer(type: String) = node("EMM", node("mobileIdentity", leaf("type", type), leaf("digits", "001010000000001")))
        assertEquals(listOf(fact(FactKind.IMSI_GIVEN)), facts(L3Layer.LTE_EMM, "Identity Response", answer("IMSI"), uplink = true))
        assertEquals(listOf(fact(FactKind.IMEI_GIVEN)), facts(L3Layer.GMM, "Identity Response", answer("IMEISV"), uplink = true))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.GSM_MM, "Identity Response", answer("TMSI"), uplink = true))
        fun nr(scheme: String) = node("5GMM", leaf("messageType", "0x5c"), node("mobileIdentity", leaf("type", "SUCI"), leaf("protectionScheme", scheme)))
        assertEquals(listOf(fact(FactKind.SUCI_PLAIN)), facts(L3Layer.NR_MM, "Identity Response", nr("null scheme"), uplink = true))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.NR_MM, "Identity Response", nr("ECIES profile A"), uplink = true))
        val update = node("MM", leaf("locationUpdatingType", "0 (normal location updating)"), node("mobileIdentity", leaf("type", "IMSI")))
        assertEquals(listOf(fact(FactKind.IMSI_SENT), fact(FactKind.TAU_NEW_AREA)), facts(L3Layer.GSM_MM, "Location Updating Request", update, uplink = true))
        // The network forbids what a fake cell would ask for.
        assertEquals(listOf(fact(FactKind.GSM_REDIRECT_FORBIDDEN)), facts(L3Layer.LTE_EMM, "Tracking Area Update Accept", node("EMM", leaf("networkPolicy", "1"))))
    }

    @Test
    fun aCellThatWantsThePhoneForItselfOrOn2g() {
        val sim = MessageFacts()
        fun broadcast(name: String, tree: AsnNode) = sim.of(L3Message(1, 0, 1, L3Layer.LTE_RRC, false, "BCCH-DL-SCH", name, null, 1, 1300, ByteArray(0))) { node("BCCH-DL-SCH-Message", tree) }
        fun gsm(rank: Int) = node("sib7", list("carrierFreqsInfoList", node("x", node("carrierFreqs", leaf("startingARFCN", "62"), leaf("bandIndicator", "dcs1800")), node("commonInfo", leaf("cellReselectionPriority", "$rank")))))
        // Before the cell's own priority is known, nothing is claimed.
        assertEquals(listOf(fact(FactKind.GSM_CARRIERS, "900")), broadcast("System Information", gsm(6)))
        broadcast("System Information", node("sib3", node("cellReselectionServingFreqInfo", leaf("cellReselectionPriority", "5"))))
        assertEquals(listOf(fact(FactKind.GSM_CARRIERS, "900"), fact(FactKind.GSM_ABOVE_LTE)), broadcast("System Information", gsm(6)))
        assertEquals(listOf(fact(FactKind.GSM_CARRIERS, "900")), broadcast("System Information", gsm(1)))
        // A log without channels and PCIs: another cell's priority is not this one's.
        val blind = MessageFacts()
        fun unnamed(name: String, tree: AsnNode) = facts(L3Layer.LTE_RRC, name, node("BCCH-DL-SCH-Message", tree), facts = blind)
        fun named(cell: Long) = unnamed("System Information Block Type 1", node("systemInformationBlockType1", node("cellAccessRelatedInfo", leaf("cellIdentity", bits(cell, 28)))))
        named(256)
        unnamed("System Information", node("sib3", node("cellReselectionServingFreqInfo", leaf("cellReselectionPriority", "5"))))
        assertEquals(listOf(fact(FactKind.GSM_CARRIERS, "900"), fact(FactKind.GSM_ABOVE_LTE)), unnamed("System Information", gsm(6)))
        named(512)
        assertEquals(listOf(fact(FactKind.GSM_CARRIERS, "900")), unnamed("System Information", gsm(6)))
        fun sib1(vararg blocks: String) = node(
            "systemInformationBlockType1", node("cellAccessRelatedInfo"),
            list("schedulingInfoList", node("x", list("sib-MappingInfo")), node("x", list("sib-MappingInfo", *blocks.map { leaf("x", it) }.toTypedArray()))),
        )
        assertEquals(listOf(fact(FactKind.NO_NEIGHBOURS)), broadcast("System Information Block Type 1", sib1("sibType13-v920")))
        assertEquals(emptyList<MessageFact>(), broadcast("System Information Block Type 1", sib1("sibType3")))
    }

    @Test
    fun sipFollowsTheCall() {
        fun sip(text: String, uplink: Boolean): List<MessageFact> {
            val parsed = com.efira.app.modem.SipText(text)
            val message = L3Message(1, 0, 1, L3Layer.SIP, uplink, null, parsed.name, if (parsed.method == null) parsed.cseqMethod else null, null, null, text.toByteArray())
            return MessageFacts().of(message) { error("SIP is not decoded") }
        }
        val invite = "INVITE tel:+4915112345678 SIP/2.0\r\nTo: <tel:+4915112345678>\r\nFrom: <sip:+4917000000000@ims.example.org>;tag=1\r\n" +
            "CSeq: 1 INVITE\r\nP-Access-Network-Info: 3GPP-NR-FDD;utran-cell-id-3gpp=26203000000000001\r\n\r\nv=0\r\nm=audio 5000 RTP/AVP 116 118\r\na=rtpmap:116 EVS/16000\r\na=rtpmap:118 AMR-WB/16000\r\n"
        assertEquals(listOf(fact(FactKind.CALL_OUT, "+4915112345678"), fact(FactKind.VIA_NR)), sip(invite, uplink = true))
        val answer = "SIP/2.0 200 OK\r\nCSeq: 1 INVITE\r\n\r\nm=audio 6000 RTP/AVP 118 105\r\na=rtpmap:118 AMR-WB/16000/1\r\na=rtpmap:105 telephone-event/16000\r\n"
        assertEquals(listOf(fact(FactKind.ANSWERED), fact(FactKind.CODEC_HD, "AMR-WB")), sip(answer, uplink = false))
        val registered = "SIP/2.0 200 OK\r\nCSeq: 2 REGISTER\r\nContact: <sip:x@[::1]:5060>;expires=3600;+g.3gpp.smsip\r\n"
        assertEquals(listOf(fact(FactKind.IMS_REGISTERED, "60")), sip(registered, uplink = false))
        assertEquals(listOf(fact(FactKind.IMS_REGISTERED_ANY)), sip("SIP/2.0 200 OK\r\nCSeq: 2 REGISTER\r\n", uplink = false))
        assertEquals(listOf(fact(FactKind.CALL_END_REASON, "Normal call clearing")), sip("BYE sip:a SIP/2.0\r\nCSeq: 3 BYE\r\nReason: Q.850;cause=16;text=\"Normal call clearing\"\r\n", uplink = true))
        assertEquals(listOf(fact(FactKind.BUSY)), sip("SIP/2.0 486 Busy Here\r\nCSeq: 1 INVITE\r\n", uplink = false))
        // Call events beyond its start and end.
        assertEquals(listOf(fact(FactKind.CAUSE_EMERGENCY)), sip("INVITE urn:service:sos SIP/2.0\r\nTo: <urn:service:sos>\r\nCSeq: 1 INVITE\r\n", uplink = true))
        assertEquals(listOf(fact(FactKind.CAUSE_EMERGENCY_FOR, "ambulance")), sip("INVITE urn:service:sos.ambulance SIP/2.0\r\nCSeq: 1 INVITE\r\n", uplink = true))
        assertEquals(listOf(fact(FactKind.CAUSE_EMERGENCY_FOR, "fire brigade")), sip("INVITE urn:service:sos.fire SIP/2.0\r\nCSeq: 1 INVITE\r\n", uplink = true))
        assertEquals(listOf(fact(FactKind.CAUSE_EMERGENCY_FOR, "manually initiated eCall")), sip("INVITE urn:service:sos.ecall.manual SIP/2.0\r\nCSeq: 1 INVITE\r\n", uplink = true))
        assertEquals(listOf(fact(FactKind.CAUSE_EMERGENCY_FOR, "poison")), sip("INVITE urn:service:sos.poison SIP/2.0\r\nCSeq: 1 INVITE\r\n", uplink = true))
        val hold = "INVITE sip:a SIP/2.0\r\nTo: <tel:+4915112345678>;tag=9\r\nCSeq: 2 INVITE\r\n\r\nv=0\r\nm=audio 5000 RTP/AVP 118\r\na=sendonly\r\n"
        assertEquals(listOf(fact(FactKind.CALL_HOLD)), sip(hold, uplink = true))
        val video = "INVITE tel:+4915112345678 SIP/2.0\r\nTo: <tel:+4915112345678>\r\nCSeq: 1 INVITE\r\n\r\nv=0\r\nm=audio 5000 RTP/AVP 118\r\nm=video 5002 RTP/AVP 114\r\n"
        assertEquals(listOf(fact(FactKind.CALL_OUT, "+4915112345678"), fact(FactKind.VIDEO_CALL)), sip(video, uplink = true))
        val forwarded = "INVITE sip:me SIP/2.0\r\nFrom: <tel:+4917000000000>;tag=1\r\nTo: <tel:+4915112345678>\r\nCSeq: 1 INVITE\r\nHistory-Info: <sip:+4930000000@ims.example.org?Reason=SIP%3Bcause%3D480>;index=1\r\n"
        assertEquals(listOf(fact(FactKind.CALL_IN, "+4917000000000"), fact(FactKind.CALL_FORWARDED)), sip(forwarded, uplink = false))
        assertEquals(listOf(fact(FactKind.CALL_PROGRESS)), sip("SIP/2.0 183 Session Progress\r\nCSeq: 1 INVITE\r\n", uplink = false))
        assertEquals(listOf(fact(FactKind.CALL_FORWARDING)), sip("SIP/2.0 181 Call Is Being Forwarded\r\nCSeq: 1 INVITE\r\n", uplink = false))
        assertEquals(listOf(fact(FactKind.CALL_TRANSFER)), sip("REFER sip:a SIP/2.0\r\nCSeq: 4 REFER\r\nRefer-To: <sip:b>\r\n", uplink = true))
        val code = "INVITE sip:*100%23@ims.example.org;user=dialstring SIP/2.0\r\nTo: <sip:*100%23@ims.example.org>\r\nCSeq: 1 INVITE\r\nContent-Type: application/vnd.3gpp.ussd+xml\r\n\r\n<ussd-data><language>en</language><ussd-string>*100#</ussd-string></ussd-data>"
        assertEquals(listOf(fact(FactKind.USSD, "*100#")), sip(code, uplink = true))
        assertEquals(listOf(fact(FactKind.VOICEMAIL)), sip("NOTIFY sip:a SIP/2.0\r\nCSeq: 7 NOTIFY\r\nEvent: message-summary\r\n\r\nMessages-Waiting: yes\r\nVoice-Message: 2/8\r\n", uplink = false))
        // REGISTER: the chosen IPsec (vodafone.de: no encryption; Telekom.de: AES), the challenge, the reported state.
        val open = "REGISTER sip:ims.example.org SIP/2.0\r\nCSeq: 2 REGISTER\r\nSecurity-Verify: ipsec-3gpp;q=0.5;alg=hmac-sha-1-96;prot=esp;mod=trans;ealg=null;spi-c=1;spi-s=2;port-c=3;port-s=4\r\n"
        assertEquals(listOf(fact(FactKind.IMS_REGISTER), fact(FactKind.IMS_UNENCRYPTED)), sip(open, uplink = true))
        val closed = "REGISTER sip:ims.example.org SIP/2.0\r\nCSeq: 2 REGISTER\r\nSecurity-Verify: ipsec-3gpp;q=0.1;alg=hmac-sha-1-96;ealg=aes-cbc;spi-c=1;spi-s=2;port-c=3;port-s=4\r\n"
        assertEquals(listOf(fact(FactKind.IMS_REGISTER), fact(FactKind.IMS_ENCRYPTED, "aes-cbc")), sip(closed, uplink = true))
        assertEquals(listOf(fact(FactKind.IMS_CHALLENGE)), sip("SIP/2.0 401 Unauthorized\r\nCSeq: 1 REGISTER\r\n", uplink = false))
        assertEquals(listOf(fact(FactKind.IMS_SUBSCRIBE, "reg")), sip("SUBSCRIBE sip:a SIP/2.0\r\nCSeq: 1 SUBSCRIBE\r\nEvent: reg\r\n", uplink = true))
        val ended = "NOTIFY sip:a SIP/2.0\r\nCSeq: 5 NOTIFY\r\nEvent: reg\r\n\r\n<reginfo><registration aor=\"sip:a\" id=\"1\" state=\"terminated\"></registration></reginfo>"
        assertEquals(listOf(fact(FactKind.IMS_ENDED)), sip(ended, uplink = false))
        // SMS over IMS: the RP message in the body gives the direction (0: from the UE).
        assertEquals(listOf(fact(FactKind.SMS_IMS), fact(FactKind.SMS_OUT)), sip("MESSAGE sip:smsc SIP/2.0\r\nCSeq: 1 MESSAGE\r\nContent-Type: application/vnd.3gpp.sms\r\n\r\n\u0000\u0001", uplink = true))
    }

    @Test
    fun fiveGNasSaysVoNrSlicesAndTheSession() {
        fun nr(hex: String, sm: Boolean = false): List<MessageFact> {
            val clean = hex.replace(" ", "")
            val pdu = ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            val message = L3.nrNasMessage(1, 0, 1, pdu, false, sm = sm)!!
            return MessageFacts().of(message) { Nas.nr(it.pdu) }
        }
        // Registration Accept: IMS voice over 3GPP (VoNR), eMBB allowed.
        assertEquals(listOf(fact(FactKind.VONR), fact(FactKind.NO_EMERGENCY_IMS), fact(FactKind.SLICES, "eMBB")), nr("7e 00 42 01 01 15 02 01 01 21 01 01"))
        // Initial registration with a SUCI in the null scheme: the IMSI goes in clear.
        assertEquals(listOf(fact(FactKind.REGISTRATION), fact(FactKind.SUCI_PLAIN)), nr("7e 00 41 71 00 0d 01 62f210 f0ff 00 00 21436587f9"))
        // A session accepted: DNN and type, AMBR, 5QI 9.
        assertEquals(
            listOf(fact(FactKind.DNN, "internet · IPv4"), fact(FactKind.AMBR, "50 Mbps", "32 Mbps"), fact(FactKind.BEARER_5QI, "9")),
            nr("2e 01 01 c2 11 0000 06 06 0032 06 0020 79 0006 01 20 41 01 01 09 25 09 08 696e7465726e6574", sm = true),
        )
        // A voice flow added to a session (VoNR call).
        assertEquals(listOf(fact(FactKind.VOICE_FLOW)), nr("2e 01 02 cb 79 0006 02 20 41 01 01 01", sm = true))
        // Telekom.de's security mode command: IE 0x57 (EPS algorithms) is two octets with no length byte.
        val command = "7e 00 5d 22 00 04 f070f0f0 e1 57 22 36 01 00 19 04 f0f0c040"
        assertEquals(listOf(fact(FactKind.CIPHERING, "NAS", "AES")), nr(command))
        val tree = Nas.nr(command.replace(" ", "").let { hex -> ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() } })!!
        assertEquals("EEA2", tree.find("selectedEpsNasSecurityAlgorithms")!!.children.first().value)
        assertEquals("1", tree.find("imeisvRequest")!!.value)
        assertEquals(null, tree.find("informationElements"))
        // An element that does not fit keeps the fields decoded before it, followed by its bytes.
        assertEquals(listOf(fact(FactKind.CIPHERING, "NAS", "SNOW 3G")), nr("7e 00 5d 11 00 02 f070 2a ff 01"))
        // The UE asked for its IMEI; a detach with the switch-off bit; a session released by the network.
        assertEquals(listOf(fact(FactKind.IMEI_ASKED)), nr("7e 00 5b 03"))
        assertEquals(listOf(fact(FactKind.IMSI_ASKED)), nr("7e 00 5b 01"))
        assertEquals(listOf(fact(FactKind.SWITCH_OFF)), nr("7e 00 45 09 00 0b f2 62f220 ea 6120 c602f1c7"))
        assertEquals(listOf(fact(FactKind.DEREGISTER)), nr("7e 00 45 01 00 0b f2 62f220 ea 6120 c602f1c7"))
        assertEquals(listOf(fact(FactKind.REREGISTER)), nr("7e 00 47 05"))
        assertEquals(listOf(fact(FactKind.DEREGISTERED_BECAUSE, "illegal UE")), nr("7e 00 47 01 58 03"))
        assertEquals(listOf(fact(FactKind.AUTH_FAILED, "synch failure")), nr("7e 00 59 15 30 0e 0102030405060708090a0b0c0d0e"))
        assertEquals(listOf(fact(FactKind.SESSION_RELEASED, "regular deactivation")), nr("2e 05 05 d3 24", sm = true))
        assertEquals(listOf(fact(FactKind.SESSION_CLOSING)), nr("2e 05 05 d1", sm = true))
        // A session request (both address families), UE policy delivery, the network's time.
        assertEquals(listOf(fact(FactKind.SESSION_REQUEST, "IPv4v6")), nr("2e 05 01 c1 ffff 93", sm = true))
        assertEquals(listOf(fact(FactKind.UE_POLICY)), nr("7e 00 68 05 0002 0001"))
        // The same request returned undelivered, with the reason (5GMM cause 91).
        assertEquals(listOf(fact(FactKind.REJECTED_BECAUSE, "DNN not supported or not subscribed in the slice")), nr("7e 00 68 01 0007 2e0501c1ffff93 12 05 58 5b"))
        assertEquals(listOf(fact(FactKind.NETWORK_TIME, "2026-11-21 09:51:39 UTC+1")), nr("7e 00 54 47 62 11 12 90 15 93 40"))
        // A session accepted with one of the two requested address families; the IMS signalling flow.
        assertEquals(
            listOf(fact(FactKind.DNN, "ims · IPv6"), fact(FactKind.AMBR, "50 Mbps", "32 Mbps"), fact(FactKind.IMS_FLOW), fact(FactKind.IPV6_ONLY)),
            nr("2e 01 01 c2 12 0000 06 06 0032 06 0020 59 33 79 0006 05 20 41 01 01 05 25 04 03 696d73", sm = true),
        )
    }

    @Test
    fun twoGSaysCipheringCodecAndTheCall() {
        assertEquals(listOf(fact(FactKind.NO_CIPHERING, "RR")), facts(L3Layer.GSM_RR, "Ciphering Mode Command", node("RR", leaf("cipherModeSetting", "no ciphering"))))
        assertEquals(listOf(fact(FactKind.CIPHERING, "RR", "A5/3")), facts(L3Layer.GSM_RR, "Ciphering Mode Command", node("RR", leaf("cipherModeSetting", "start ciphering, A5/3"))))
        assertEquals(listOf(fact(FactKind.CODEC, "AMR")), facts(L3Layer.GSM_RR, "Assignment Command", node("RR", leaf("channelMode", "speech version 3"))))
        assertEquals(
            listOf(fact(FactKind.CELL, "262-01 · LAC 4660 · CI 1234")),
            facts(L3Layer.GSM_RR, "System Information Type 3", node("RR", leaf("cellIdentity", "1234"), leaf("locationAreaIdentification", "262-01 LAC 4660"))),
        )
        assertEquals(listOf(fact(FactKind.BUSY)), facts(L3Layer.GSM_CC, "Disconnect", node("CC", node("cause", leaf("causeValue", "17 (user busy)")))))
        // An emergency call's service from its category (24.008 §10.5.4.33): bit 2 is ambulance; 0 names none.
        val emergency = NasGsm.decode(hex("034e 0407 60080402000581 4008 04026004 00021f02 2e0102"), uplink = true)!!
        assertEquals("0x02 (ambulance)", emergency.find("emergencyCategory")?.value)
        assertEquals(listOf(fact(FactKind.CAUSE_EMERGENCY_FOR, "ambulance")), facts(L3Layer.GSM_CC, "Emergency Setup", emergency, uplink = true))
        val unnamed = NasGsm.decode(hex("034e 2e0100"), uplink = true)!!
        assertEquals("0x00 (no category)", unnamed.find("emergencyCategory")?.value)
        assertEquals(listOf(fact(FactKind.CAUSE_EMERGENCY)), facts(L3Layer.GSM_CC, "Emergency Setup", unnamed, uplink = true))
        assertEquals("0x41 (police, automatically initiated eCall)", NasGsm.decode(hex("034e 2e0141"), uplink = true)!!.find("emergencyCategory")?.value)
        assertEquals(
            listOf(fact(FactKind.REJECTED_BECAUSE, "no suitable cells in location area")),
            facts(L3Layer.GSM_MM, "Location Updating Reject", node("MM", leaf("rejectCause", "15 (no suitable cells in location area)"))),
        )
        assertEquals(listOf(fact(FactKind.IMSI_ASKED)), facts(L3Layer.GSM_MM, "Identity Request", node("MM", leaf("identityType", "1 (IMSI)"))))
        assertEquals(listOf(fact(FactKind.IMEI_ASKED)), facts(L3Layer.GSM_MM, "Identity Request", node("MM", leaf("identityType", "3 (IMEISV)"))))
        assertEquals(
            listOf(fact(FactKind.SESSION_RELEASED, "regular deactivation")),
            facts(L3Layer.GSM_SM, "Deactivate PDP Context Request", node("SM", leaf("smCause", "36 (regular deactivation)"))),
        )
    }

    @Test
    fun twoGsPacketChannelAndRadio() {
        // As an X52 logged them on Telekom.de 2G: an immediate uplink assignment (EDGE, MCS-6), the UE 1.7 km
        // away by its timing advance.
        val assignment = node("RR", leaf("assigns", "a TBF"), leaf("timingAdvance", "3"), node("iaRestOctets", node("egprsPacketUplinkAssignment", leaf("egprsChannelCodingCommand", "MCS-6"))))
        assertEquals(listOf(fact(FactKind.PACKET_CHANNEL, "↑ EDGE MCS-6"), fact(FactKind.TIMING_ADVANCE, "3", "1.7")), facts(L3Layer.GSM_RR, "Immediate Assignment", assignment))
        assertEquals(listOf(fact(FactKind.TIMING_ADVANCE_NEAR, "0", "0.6")), facts(L3Layer.GSM_RR, "Physical Information", node("RR", leaf("timingAdvance", "0"))))
        val sim = MessageFacts()
        val down = node("RLC/MAC", leaf("timeslotAllocation", "4, 5, 6, 7"), leaf("egprsWindowSize", "512"))
        assertEquals(listOf(fact(FactKind.PACKET_CHANNEL, "↓ EDGE 4 TS")), facts(L3Layer.GSM_RMAC, "Packet Downlink Assignment", down, facts = sim))
        val up = node("RLC/MAC", leaf("channelCodingCommand", "CS-3"), node("dynamicAllocation", leaf("usfGranularity", "one block"), leaf("usfTn3", "1"), leaf("usfTn4", "0")))
        assertEquals(listOf(fact(FactKind.PACKET_CHANNEL, "↑ GPRS CS-3 2 TS")), facts(L3Layer.GSM_RMAC, "Packet Uplink Assignment", up, facts = sim, uplink = false))
        // Acknowledgements repeat the coding scheme: only a change is reported.
        fun ack(coding: String) = facts(L3Layer.GSM_RMAC, "Packet Uplink Ack/Nack", node("RLC/MAC", leaf("channelCodingCommand", coding)), facts = sim)
        assertEquals(emptyList<MessageFact>(), ack("CS-3"))
        assertEquals(listOf(fact(FactKind.UPLINK_CODING, "CS-4")), ack("CS-4"))
        assertEquals(listOf(fact(FactKind.TIMING_ADVANCE, "2", "1.1")), facts(L3Layer.GSM_RMAC, "Packet Power Control/Timing Advance", node("RLC/MAC", leaf("timingAdvanceValue", "2"))))
        // Broadcast: EDGE, a barred cell; a paging by IMSI; a handover failure cause; data suspended for a call.
        assertEquals(listOf(fact(FactKind.EDGE)), facts(L3Layer.GSM_RR, "System Information Type 13", node("RR", node("gprsCellOptions", node("extension", leaf("egprs", "supported"))))))
        assertEquals(listOf(fact(FactKind.CELL_BARRED)), facts(L3Layer.GSM_RR, "System Information Type 4", node("RR", node("rachControlParameters", leaf("cellBarAccess", "barred")))))
        assertEquals(listOf(fact(FactKind.PAGING_IMSI)), facts(L3Layer.GSM_RR, "Paging Request Type 1", node("RR", node("mobileIdentity1", leaf("type", "IMSI"), leaf("digits", "262010000000001")))))
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.GSM_RR, "Paging Request Type 1", node("RR", node("mobileIdentity1", leaf("type", "TMSI/P-TMSI"), leaf("tmsi", "f0573e35")))))
        assertEquals(
            listOf(fact(FactKind.HANDOVER_FAILED, "abnormal release, timer expired")),
            facts(L3Layer.GSM_RR, "Handover Failure", node("RR", leaf("rrCause", "3 (abnormal release, timer expired)")), uplink = true),
        )
        assertEquals(listOf(fact(FactKind.DATA_SUSPENDED)), facts(L3Layer.GSM_RR, "GPRS Suspension Request", node("RR"), uplink = true))
    }

    @Test
    fun theRarerTurnsOfAConnection() {
        val hot = node("UL-DCCH-Message", node("overheatingAssistance", node("reducedMaxCCs", leaf("reducedCCsDL", "1"))), node("releasePreference-r16", leaf("preferredRRC-State-r16", "idle")))
        assertEquals(listOf(fact(FactKind.OVERHEATING), fact(FactKind.RELEASE_ASKED)), facts(L3Layer.NR_RRC, "UE Assistance Information", hot, uplink = true))
        assertEquals(
            listOf(fact(FactKind.POWER_SAVING)),
            facts(L3Layer.LTE_RRC, "UE Assistance Information", node("UL-DCCH-Message", leaf("powerPrefIndication-r11", "lowPowerConsumption")), uplink = true),
        )
        assertEquals(emptyList<MessageFact>(), facts(L3Layer.LTE_RRC, "UE Assistance Information", node("UL-DCCH-Message", leaf("powerPrefIndication-r11", "normal")), uplink = true))
        // Reported by name alone.
        val nothing = node("DL-DCCH-Message")
        assertEquals(listOf(fact(FactKind.COUNTER_CHECK)), facts(L3Layer.LTE_RRC, "Counter Check", nothing))
        assertEquals(listOf(fact(FactKind.RESUMED)), facts(L3Layer.NR_RRC, "RRC Resume", nothing))
        assertEquals(listOf(fact(FactKind.LOGGED_MEASUREMENTS)), facts(L3Layer.NR_RRC, "Logged Measurement Configuration", nothing))
        assertEquals(listOf(fact(FactKind.SYSTEM_INFO_ASKED)), facts(L3Layer.NR_RRC, "RRC System Info Request", nothing, uplink = true))
        // A conditional handover prepared for two cells; a carrier deprioritised after a reject; idle measurements.
        val ahead = node("DL-DCCH-Message", node("conditionalReconfiguration-r16", list("condReconfigToAddModList-r16", node("x", leaf("condReconfigId-r16", "1")), node("x", leaf("condReconfigId-r16", "2")))))
        assertEquals(listOf(fact(FactKind.CONDITIONAL_HANDOVER, "2")), facts(L3Layer.NR_RRC, "RRC Reconfiguration", ahead))
        val reject = node("DL-CCCH-Message", leaf("waitTime", "8"), node("deprioritisationReq-r11", leaf("deprioritisationType-r11", "frequency"), leaf("deprioritisationTimer-r11", "min15")))
        assertEquals(listOf(fact(FactKind.REJECTED_WAIT, "8"), fact(FactKind.DEPRIORITISED_CARRIER, "15")), facts(L3Layer.LTE_RRC, "RRC Connection Reject", reject))
        val release = node("DL-DCCH-Message", node("deprioritisationReq", leaf("deprioritisationType", "nr"), leaf("deprioritisationTimer", "min5")), node("measIdleConfig-r16", node("setup")))
        assertEquals(listOf(fact(FactKind.DEPRIORITISED_ALL, "5"), fact(FactKind.IDLE_MEASUREMENTS)), facts(L3Layer.NR_RRC, "RRC Release", release))
        // 3G: a failed reconfiguration, the UE ending its PS session, a paging on its dedicated channel.
        assertEquals(
            listOf(fact(FactKind.RECONFIGURATION_FAILED, "physicalChannelFailure")),
            facts(L3Layer.UMTS_RRC, "Radio Bearer Setup Failure", node("UL-DCCH-Message", node("failureCause", node("physicalChannelFailure"))), uplink = true),
        )
        assertEquals(
            listOf(fact(FactKind.FAST_DORMANCY)),
            facts(L3Layer.UMTS_RRC, "Signalling Connection Release Indication", node("UL-DCCH-Message", leaf("signallingConnectionReleaseIndicationCause", "uERequestedPSDataSessionEnd")), uplink = true),
        )
        assertEquals(listOf(fact(FactKind.PAGED_CS)), facts(L3Layer.UMTS_RRC, "Paging Type 2", node("DL-DCCH-Message", leaf("cn-DomainIdentity", "cs-domain"), leaf("pagingCause", "terminatingConversationalCall"))))
        assertEquals(listOf(fact(FactKind.SECURITY_FAILED)), facts(L3Layer.UMTS_RRC, "Security Mode Failure", nothing, uplink = true))
    }

    @Test
    fun threeGDecodedByItsSchemaSaysWhatHappens() {
        // UPER encodings from 25.331 (V17.1.0), decoded by the app's schema.
        val decoder = MessageDecoder { java.io.File("src/main/assets", it).inputStream() }
        fun umts(channel: String, hex: String): List<MessageFact> {
            val pdu = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            val message = L3.umtsRrcMessage(1, 0, 1, channel, pdu, null, null)
            return MessageFacts().of(message) { decoder.decode(it) }
        }
        assertEquals(listOf(fact(FactKind.CAUSE_VOICE)), umts("UL-CCCH", "20900101012345678900"))
        assertEquals(listOf(fact(FactKind.CONGESTION)), umts("DL-DCCH", "3c06"))
        assertEquals(listOf(fact(FactKind.NO_CIPHERING, "RRC")), umts("DL-DCCH", "40800030003000"))
        // A CM Service Request inside an Initial Direct Transfer: an outgoing call.
        assertEquals(listOf(fact(FactKind.IMSI_SENT), fact(FactKind.CAUSE_VOICE)), umts("UL-DCCH", "14000000782920881a98cd104148808192a3b4c7c8"))
    }

    @Test
    fun threeGMeasurementsAsTheirEvents() {
        val sim = MessageFacts()
        fun umts(name: String, tree: AsnNode) = sim.of(L3Message(1, 0, 1, L3Layer.UMTS_RRC, name == "Measurement Report", "DL-DCCH", name, null, 5, 10663, ByteArray(0))) { tree }
        fun order(id: Int, vararg criteria: AsnNode) = umts("Measurement Control", node("DL-DCCH-Message", node("measurementControl", leaf("measurementIdentity", "$id"), node("measurementCommand", node("setup", *criteria)))))
        // Thresholds: from −24 up Ec/N0, below RSCP; ranges in half dB; the traffic volume's event is a value.
        assertEquals(
            listOf(fact(FactKind.MEASURES, "2d < −105 dBm · 2f > −102 dBm")),
            order(1, node("interFrequencyMeasurement", list("interFreqEventList", node("x", node("event2d", leaf("usedFreqThreshold", "-105"))), node("x", node("event2f", leaf("usedFreqThreshold", "-102")))))),
        )
        assertEquals(
            listOf(fact(FactKind.MEASURES, "1a 4 dB · 1b 6 dB · 1f < −16 dB")),
            order(
                2,
                list(
                    "eventCriteriaList", node("x", node("event", node("e1a", leaf("reportingRange", "8")))), node("x", node("event", node("e1b", leaf("reportingRange", "12")))),
                    node("x", node("event", node("e1f", leaf("thresholdUsedFrequency", "-16")))),
                ),
            ),
        )
        assertEquals(listOf(fact(FactKind.MEASURES, "4a > 512 B · 4b < 2 kB")), order(3, list("transChCriteriaList", node("x", leaf("eventID", "e4a"), leaf("reportingThreshold", "th512")), node("x", leaf("eventID", "e4b"), leaf("reportingThreshold", "th2k")))))
        assertEquals(listOf(fact(FactKind.MEASURES, "6a > 23 dBm · 6d")), order(4, list("ue-InternalEventParamList", node("x", node("event6a", leaf("transmittedPowerThreshold", "23"))), node("x", node("event6d")))))
        fun report(id: Int, results: AsnNode?, vararg more: AsnNode) =
            umts("Measurement Report", node("UL-DCCH-Message", node("measurementReport", *listOfNotNull(leaf("measurementIdentity", "$id"), *more, results?.let { node("eventResults", it) }).toTypedArray())))
        fun cell(code: Int, level: Int, quality: Int) =
            node("x", node("modeSpecificInfo", node("fdd", node("primaryCPICH-Info", leaf("primaryScramblingCode", "$code")), leaf("cpich-Ec-N0", "$quality"), leaf("cpich-RSCP", "$level"))))
        val heard = node("measuredResults", list("intraFreqMeasuredResultsList", cell(172, 18, 31), cell(9, 30, 37)))
        fun about(event: String, code: Int) = node("intraFreqEventResults", leaf("eventID", event), node("cellMeasurementEventResults", list("fdd", node("x", leaf("primaryScramblingCode", "$code")))))
        // The event's cell with its values from the same report; RSCP 18 is −98 dBm, Ec/N0 31 is −9 dB.
        val joins = report(2, about("e1a", 172), heard)
        assertEquals(listOf(fact(FactKind.MEAS_1A, "PSC 172 −98 dBm −9 dB")), joins)
        assertEquals(listOf("WCDMA(10663/172 -98) PSC 172"), cells(joins))
        assertEquals(listOf(fact(FactKind.MEAS_1D, "PSC 9 −86 dBm −6 dB")), report(2, about("e1d", 9), heard))
        // Events of the cell itself, by the threshold ordered; without the order in the log, in words.
        assertEquals(listOf(fact(FactKind.SIGNAL_BELOW, "2d", "−105 dBm")), report(1, node("interFreqEventResults", leaf("eventID", "e2d"))))
        assertEquals(listOf(fact(FactKind.SIGNAL_ABOVE, "2f", "−102 dBm")), report(1, node("interFreqEventResults", leaf("eventID", "e2f"))))
        assertEquals(listOf(fact(FactKind.SIGNAL_WEAK, "2d")), report(9, node("interFreqEventResults", leaf("eventID", "e2d"))))
        assertEquals(listOf(fact(FactKind.TRAFFIC_ABOVE, "512 B")), report(3, node("trafficVolumeEventResults", leaf("trafficVolumeEventIdentity", "e4a"))))
        assertEquals(listOf(fact(FactKind.TRANSMIT_ABOVE, "23 dBm")), report(4, node("ue-InternalEventResults", node("event6a"))))
        assertEquals(listOf(fact(FactKind.TRANSMIT_FULL)), report(4, node("ue-InternalEventResults", node("event6d"))))
        // Periodic: the cells heard. LTE found from 3G is in an extension of the report.
        assertEquals(listOf(fact(FactKind.MEAS, "PSC 172 −98 dBm −9 dB, PSC 9 −86 dBm −6 dB")), report(5, null, heard))
        val lte = node("eutra-EventResults", leaf("eventID", "e3c"), list("eutra-EventResultsList", node("x", leaf("earfcn", "1850"), list("reportedCells", leaf("x", "450")))))
        assertEquals(listOf(fact(FactKind.MEAS_3C, "B3 · PCI 450")), report(6, null, lte))
        // Compressed mode, told once; the end of a measurement; a new connection forgets the orders.
        fun pattern(status: String) = node("DL-DCCH-Message", list("tgp-SequenceList", node("x", leaf("tgpsi", "1"), node("tgps-Status", node(status)))))
        assertEquals(listOf(fact(FactKind.GAPS_ON_ANY)), umts("Physical Channel Reconfiguration", pattern("activate")))
        assertEquals(emptyList<MessageFact>(), umts("Physical Channel Reconfiguration", pattern("activate")))
        assertEquals(listOf(fact(FactKind.GAPS_OFF)), umts("Physical Channel Reconfiguration", pattern("deactivate")))
        assertEquals(
            listOf(fact(FactKind.MEASURES_OFF, "2d · 2f")),
            umts("Measurement Control", node("DL-DCCH-Message", node("measurementControl", leaf("measurementIdentity", "1"), node("measurementCommand", node("release"))))),
        )
        umts("RRC Connection Request", node("UL-CCCH-Message"))
        assertEquals(listOf(fact(FactKind.MEAS, "4a")), report(3, node("trafficVolumeEventResults", leaf("trafficVolumeEventIdentity", "e4a"))))
    }

    @Test
    fun threeGsBroadcastAndCapabilities() {
        fun umts(name: String, tree: AsnNode) = facts(L3Layer.UMTS_RRC, name, tree)
        assertEquals(listOf(fact(FactKind.PERIODIC_UPDATE_HOURS, "6")), umts("SysInfoType 1", node("SysInfoType1", list("cn-DomainSysInfoList", node("x", node("cn-Type", node("gsm-MAP", leaf("t3212", "360 min"))))))))
        assertEquals(
            listOf(fact(FactKind.CAMP_LEVEL, "−115"), fact(FactKind.CELL_UPLINK_POWER, "24")),
            umts("SysInfoType 3", node("SysInfoType3", node("cellSelectReselectInfo", leaf("q-RxlevMin", "-58"), leaf("maxAllowedUL-TX-Power", "24")))),
        )
        assertEquals(
            listOf(fact(FactKind.REFERENCE_POWER, "33"), fact(FactKind.HSPA_CELL, "HSDPA/HSUPA")),
            umts("SysInfoType 5", node("SysInfoType5", leaf("primaryCPICH-TX-Power", "33"), leaf("hsdpa-CellIndicator", "hsdpa-CapableCell"), leaf("edch-CellIndicator", "edch-CapableCell"))),
        )
        // Blocks inside a BCH message, and one that ended in it after several.
        fun block(type: String, data: AsnNode) = node("x", leaf("sib-Type", type), node("sib-Data-variable", data))
        val bch = node(
            "BCCH-BCH-Message", list("completeSIB-List", block("systemInformationBlockType7", leaf("ul-Interference", "-103"))),
            node("assembledSystemInformation", node("systemInformationBlockType5", leaf("pieces", "3"), leaf("primaryCPICH-TX-Power", "30"))),
        )
        assertEquals(listOf(fact(FactKind.UPLINK_NOISE, "−103"), fact(FactKind.REFERENCE_POWER, "30")), umts("System Information-BCH", bch))
        // Shared networks: without an MCC of their own they have the master block's, and that one itself may be left out.
        fun mib(own: String) = node(
            "MasterInformationBlock", node("plmn-Identity", digits("mcc", "001"), digits("mnc", "01")),
            node("multiplePLMN-List", leaf("mibPLMN-Identity", own), list("multiplePLMNs", node("x", digits("mnc", "02")), node("x", digits("mcc", "999"), digits("mnc", "03")))),
        )
        assertEquals(listOf(fact(FactKind.CELL, "001-01"), fact(FactKind.SHARED_NETWORK, "001-01, 001-02, 999-03")), umts("MIB", mib("true")))
        assertEquals(listOf(fact(FactKind.CELL, "001-01"), fact(FactKind.SHARED_NETWORK, "001-02, 999-03")), umts("MIB", mib("false")))
        val phone = node("UL-DCCH-Message", leaf("hsdsch-physical-layer-category", "10"), leaf("hsdsch-physical-layer-category-ext2", "24"), leaf("edch-PhysicalLayerCategory", "6"), leaf("supportOfEUTRAFDD", "doesSupportEUTRAFDD"))
        assertEquals(listOf(fact(FactKind.CAPS_SENT, "HSDPA Cat 24 · HSUPA Cat 6 · LTE")), umts("RRC Connection Setup Complete", phone))
        assertEquals(listOf(fact(FactKind.UMTS_LINK, "↓64QAM")), umts("Radio Bearer Reconfiguration", node("DL-DCCH-Message", leaf("dl-64QAM-Configured", "true"))))
    }

    @Test
    fun twoGsCellAndReports() {
        fun gsm(name: String, vararg fields: AsnNode, arfcn: Int? = 62) = MessageFacts().of(L3Message(1, 0, 1, L3Layer.GSM_RR, null, null, name, null, null, arfcn, ByteArray(0))) { node("RR", *fields) }
        val selection = node("cellSelectionParameters", leaf("msTxpwrMaxCch", "5"), leaf("rxlevAccessMin", "-106 dBm"))
        assertEquals(listOf(fact(FactKind.CAMP_LEVEL, "−106"), fact(FactKind.CELL_UPLINK_POWER, "33"), fact(FactKind.PERIODIC_UPDATE_HOURS, "1")), gsm("System Information Type 3", selection, leaf("t3212", "60 min")))
        assertEquals(listOf(fact(FactKind.CAMP_LEVEL, "−106"), fact(FactKind.CELL_UPLINK_POWER, "20")), gsm("System Information Type 4", selection, arfcn = 712))
        assertEquals("the band is not known", listOf(fact(FactKind.CAMP_LEVEL, "−106")), gsm("System Information Type 4", selection, arfcn = null))
        assertEquals(listOf(fact(FactKind.CELL_CHANNELS, "9, 48")), gsm("System Information Type 1", node("cellChannelDescription", leaf("count", "2"), leaf("arfcns", "9, 48"))))
        assertEquals(listOf(fact(FactKind.GPRS_ONLY)), gsm("System Information Type 13", leaf("egprs", "not supported")))
        // SI 2quater: several LTE channels at one priority, a bandwidth beside some; 3G's channels in an earlier part.
        val quater = arrayOf(
            node("servingCellPriority", leaf("geranPriority", "1")),
            node("eutranParameters", leaf("eutranStart", "0"), node("[0]", leaf("earfcns", "1300, 6400 (6 RB)"), leaf("eutranPriority", "6")), node("[1]", leaf("earfcns", "3749"), leaf("eutranPriority", "4"))),
        )
        assertEquals(listOf(fact(FactKind.OWN_PRIORITY, "1"), fact(FactKind.LTE_CARRIERS, "B3/B20 › B8")), gsm("System Information Type 2quater", *quater))
        // The same sent in pieces to a phone busy with data.
        val pieces = node("RLC/MAC", node("assembledSystemInformation", node("BCCH", leaf("pieces", "2"), leaf("messageType", "0x07 (System Information Type 2quater)"), *quater)))
        val busy = L3Message(1, 0, 1, L3Layer.GSM_RMAC, false, null, "Packet Serving Cell Data", null, null, null, ByteArray(0)).with(null, null, emptyList(), listOf(JoinedBlock("BCCH", ByteArray(1), 2)))
        assertEquals(listOf(fact(FactKind.OWN_PRIORITY, "1"), fact(FactKind.LTE_CARRIERS, "B3/B20 › B8")), MessageFacts().of(busy) { pieces })
        assertEquals(listOf(fact(FactKind.UMTS_CARRIERS, "B1")), gsm("System Information Type 2quater", list("utranFdd", node("x", leaf("uarfcn", "10688"), leaf("scramblingCodes", "54")))))
        // A report in a call: BSIC in its two colour codes. A serving cell not measured is left out.
        fun report(valid: String) = gsm(
            "Measurement Report",
            node(
                "measurementResults", leaf("measValid", valid), leaf("rxlevFullServingCell", "-81 dBm"), leaf("rxqualFullServingCell", "0"), leaf("neighbours", "3"),
                node("neighbour1", leaf("rxlev", "-78 dBm"), leaf("bsic", "65")), node("neighbour2", leaf("rxlev", "-91 dBm"), leaf("bsic", "40")), node("neighbour3", leaf("rxlev", "-95 dBm"), leaf("bsic", "12")),
            ),
        )
        assertEquals(listOf(fact(FactKind.MEAS, "−81 dBm · RxQual 0 · BSIC 65 −78 dBm, BSIC 40 −91 dBm +1")), report("valid"))
        assertEquals(listOf("GSM(-1/53 -78) BSIC 65", "GSM(-1/32 -91) BSIC 40", "GSM(-1/10 -95) BSIC 12"), cells(report("valid")))
        assertEquals(listOf(fact(FactKind.MEAS, "BSIC 65 −78 dBm, BSIC 40 −91 dBm +1")), report("not valid"))
        // What an accept on 2G and 3G adds.
        val accept = node("GMM", leaf("periodicRaUpdateTimer", "54 min"), list("equivalentPlmns", leaf("x", "262-03"), leaf("x", "262-07")))
        assertEquals(listOf(fact(FactKind.EQUIVALENT_NETWORKS, "262-03, 262-07"), fact(FactKind.PERIODIC_UPDATE, "54")), facts(L3Layer.GMM, "Routing Area Update Accept", accept))
    }

    @Test
    fun prioritiesReadHighestFirst() {
        assertEquals("B7 › B3 › B1/B8", MessageFacts.ordered(listOf("B7" to 7.0, "B1" to 4.0, "B3" to 5.0, "B8" to 4.0)))
        assertEquals("n78 · n1", MessageFacts.ordered(listOf("n78" to null, "n1" to null, "n78" to null)))
    }
}
