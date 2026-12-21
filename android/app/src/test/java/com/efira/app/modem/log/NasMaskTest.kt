package com.efira.app.modem.log

import com.efira.app.modem.Rat
import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.NasGsm
import com.efira.app.modem.asn1.NasLte
import com.efira.app.modem.asn1.NasNr
import com.efira.app.modem.asn1.NestedNas
import com.efira.app.modem.log.NasMask.Kind
import com.efira.app.modem.log.RrcMaskTest.Companion.find
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** NasMask: NAS messages with identities and locations replaced. Made-up identities. */
class NasMaskTest {
    private val known = KnownIds()
    private val mask = IdMask(Random(3), known, shift = AnonymousLog.BEGINNING - 1_780_000_000_000)

    private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun decode(message: ByteArray, kind: Kind, uplink: Boolean?): AsnNode = when (kind) {
        Kind.LTE -> NasLte.decode(message, uplink)
        Kind.NR -> NasNr.decode(message)
        Kind.GSM -> NasGsm.decode(message, uplink)
    }!!

    /** [hex] masked and decoded: as many fields as before, and no known identity left. */
    private fun masked(hex: String, kind: Kind, uplink: Boolean? = false): AsnNode {
        val message = bytes(hex)
        assertTrue(NasMask.walk(message, kind, uplink, Learning(message, known)))
        val out = message.copyOf()
        assertTrue(NasMask.walk(message, kind, uplink, Masking(out, mask)))
        val looking = Looking(out, known)
        assertTrue(NasMask.walk(out, kind, uplink, looking))
        assertNull(looking.found)
        // The mask keeps only a TPDU's type, so its fields are not compared.
        fun names(node: AsnNode): String = node.name + if (node.name == "tpdu") "" else node.children.map(::names).toString()
        return decode(out, kind, uplink).also { assertEquals(names(decode(message, kind, uplink)), names(it)) }
    }

    @Test
    fun anAttachKeepsItsWaysAndNamesNobody() {
        // GUTI 262-02, group 0x8001, MME 0x2A, M-TMSI 0x12345678; TAC 0x1234; the bearer: APN, address, options.
        val tree = masked(
            "07 42 02 49 06 00 52f530 1234 00 2d 52 01 c1 01 09 04 03696d73 09 02 0000000000000001 27 17 80 000d 04 08080808 000c 04 0a0b0c0d 0010 02 05dc 0003 00 " +
                "50 0b f6 62f220 8001 2a 12345678 59 49 64 01 01",
            Kind.LTE,
        )
        assertEquals("49", "%x".format(0x49).also { assertEquals("54 min", tree.find("t3412Value")!!.value) })
        assertEquals(mapOf("type" to "GUTI", "plmn" to "262-02"), tree.find("guti")!!.children.take(2).associate { it.name to it.value })
        assertEquals("%08x".format(mask.temporary(0x12345678, 32)), tree.find("guti")!!.find("m-TMSI")!!.value)
        assertEquals(mask.temporary(0x2a, 8).toString(), tree.find("guti")!!.find("mmeCode")!!.value)
        assertEquals("255-03 TAC ${mask.area(Rat.LTE, 0x1234)}", tree.find("taiList")!!.children.single().value)
        assertEquals("ims", tree.find("accessPointName")!!.value)
        assertEquals("IPv6", tree.find("pdnAddress")!!.find("type")!!.value)
        assertEquals("0000000000000000", tree.find("ipv6InterfaceIdentifier")!!.value)
        // The options keep the requests and the MTU, not the server addresses.
        assertEquals(
            listOf("dnsServerIpv4Address : 0.0.0.0", "pcscfIpv4Address : 0.0.0.0", "ipv4LinkMtu : 1500", "dnsServerIpv6AddressRequest : null"),
            tree.find("protocolConfigurationOptions")!!.children.map { "${it.name} : ${it.value}" },
        )
        // Only the UE's own values are searched for in the rest of the copy (server addresses are the operator's).
        assertEquals(setOf(0x12345678L), known.temporary)
        assertEquals(setOf(1L), known.interfaces)
        assertEquals(emptySet<Long>(), known.ipv4)
    }

    @Test
    fun theNetworksClockGoesTheLogsWay() {
        // The log starts at 2026-05-28 20:26:40 UTC (1 780 000 000 s).
        val tree = masked("07 61 43 08 81 6f19a805229701 47 62 50 82 02 62 04 80", Kind.LTE)
        assertEquals("2000-01-01 00:00:00 UTC+0", tree.find("universalTimeAndLocalTimeZone")!!.value)
        assertEquals(NasLte.decode(bytes("07 61 43 08 81 6f19a805229701"), false)!!.find("fullNameForNetwork")!!.value, tree.find("fullNameForNetwork")!!.value)
        assertEquals("UTC+0", masked("07 61 46 80", Kind.LTE).find("localTimeZone")!!.value)
    }

    @Test
    fun aRegistrationKeepsWhatTheSimIsFor() {
        // The UE usage setting (IEI 0x18) identifies nobody, so it stays.
        assertEquals("data centric", masked("7e 00 41 71 00 0d 01 62f210 f0ff 00 00 21436587f9 18 01 01", Kind.NR, true).find("ueUsageSetting")!!.value)
        assertEquals("voice centric", masked("7e 00 41 71 00 0d 01 62f210 f0ff 00 00 21436587f9 18 01 00", Kind.NR, true).find("ueUsageSetting")!!.value)
    }

    @Test
    fun digitsAreZeroes() {
        assertEquals(setOf('0'), masked("07 56 08 29 26 10 21 43 65 87 09", Kind.LTE, true).find("digits")!!.value!!.toSet())
        assertEquals("IMSI", masked("07 56 08 29 26 10 21 43 65 87 09", Kind.LTE, true).find("type")!!.value)
        // A SUCI in clear keeps its network.
        val suci = masked("7e 00 41 71 00 0d 01 62f210 f0ff 00 00 21436587f9", Kind.NR, true).find("mobileIdentity")!!
        assertEquals("262-01", suci.find("plmn")!!.value)
        assertEquals(setOf('0'), suci.find("schemeOutput")!!.value!!.toSet())
        // Learned before zeroing: the IMSI, the SUCI's network and own part, an IMEISV.
        masked("7e 00 5c 00 09 35 25 90 09 10 67 41 08 f1", Kind.NR, true)
        assertEquals(setOf("262011234567890", "26201123456789", "3520990017614801"), known.digits)
    }

    @Test
    fun a5gPhoneIsTheSameEverywhere() {
        val guti = masked("7e 00 42 01 01 77 00 0b f2 62f220 ea 6120 c602f1c7 54 07 00 62f220 001234", Kind.NR).find("guti")!!
        val service = masked("7e 00 4c 10 00 07 f4 6120 c602f1c7", Kind.NR, true).find("sTmsi")!!
        for (name in listOf("amfSetId", "amfPointer", "tmsi")) assertEquals(guti.find(name)!!.value, service.find(name)!!.value)
        assertNotEquals("c602f1c7", service.find("tmsi")!!.value)
        val bare = mask.amfTmsi(0x6120C602F1C7, 48)
        assertEquals("%08x".format(bare and 0xFFFFFFFF), service.find("tmsi")!!.value)
        assertEquals(setOf(0x1234), known.areas)
        assertEquals(setOf(0xC602F1C7L), known.temporary)
    }

    @Test
    fun aSessionKeepsItsKindNotItsAddress() {
        val tree = masked("2e 01 01 c2 11 0006 01 0003 310101 06 06 0032 06 0020 29 05 01 0a0b0c0d 22 04 01 0000ab 79 0006 01 20 41 01 01 09 25 0b 0a 6d79636f6d70616e7921", Kind.NR)
        assertEquals("9", tree.find("fiveQi")!!.value)
        assertEquals("0.0.0.0", tree.find("ipv4")!!.value)
        assertEquals(setOf(0x0A0B0C0DL), known.ipv4)
        assertEquals("eMBB · SD 000000", tree.find("sNssai")!!.value)
        // A private DNN is hidden; a public one like internet.telekom stays.
        assertEquals("xxxxxxxxxx", tree.find("dnn")!!.value)
        assertEquals("000000000000", tree.find("authorizedQosRules")!!.value)
        assertEquals(listOf("internet.telekom", "mobile.o2.uk", "xxxx.vpn".replace("vpn", "xxx")), listOf("internet.telekom", "mobile.o2.uk", "acme.vpn").map { String(AccessPoints.masked(label(it))).drop(1).map { c -> if (c < ' ') '.' else c }.joinToString("") })
    }

    private fun label(name: String): ByteArray = name.split('.').flatMap { listOf(it.length.toByte()) + it.toByteArray().toList() }.toByteArray()

    @Test
    fun aShortMessageSaysOnlyThatItIsOne() {
        // CP-DATA with network RP-DATA: the service centre, the sender, "hello".
        val tree = masked("09 01 19 01 2a 07 91 947101670000 00 0d 04 0b 91 9471016700f0 0000 0000", Kind.GSM)
        assertEquals("1 (RP-DATA, network to MS)", tree.find("rpMessageType")!!.value)
        assertEquals(setOf('0'), tree.find("rpOriginatorAddress")!!.find("digits")!!.value!!.toSet())
        val unit = tree.find("tpdu")!!
        assertEquals("0 (SMS-DELIVER)", unit.find("tpMessageType")!!.value)
        assertEquals("", unit.find("tpOriginatingAddress")!!.find("digits")!!.value)
        // The service centre's and the sender's numbers, learned before zeroing.
        assertEquals(setOf("491710760000", "49171076000"), known.digits)
        // The same inside LTE's NAS transport.
        val lte = NasMask.walk(bytes("07 62 1c 09 01 19 01 2a 07 91 947101670000 00 0d 04 0b 91 9471016700f0 0000 0000"), Kind.LTE, false, Looking(bytes("07 62 1c 09 01 19 01 2a 07 91 947101670000 00 0d 04 0b 91 9471016700f0 0000 0000"), known).also { looking ->
            NasMask.walk(looking.data.copyOf(), Kind.LTE, false, looking)
            assertNotNull(looking.found)
        })
        assertTrue(lte)
    }

    @Test
    fun aCallKeepsItsCauseNotItsNumber() {
        assertEquals(setOf('0'), masked("03 05 04 03 a0 20 80 5e 07 91 94 71 01 67 00 f0", Kind.GSM).find("calledPartyBcdNumber")!!.find("digits")!!.value!!.toSet())
        assertEquals(setOf("49171076000"), known.digits)
        assertEquals(NasGsm.decode(bytes("03 25 02 e0 90"), false)!!.find("causeValue")!!.value, masked("03 25 02 e0 90", Kind.GSM).find("causeValue")!!.value)
        val update = masked("05 08 70 62f220 1234 57 05 f4 aabbccdd", Kind.GSM, true)
        assertEquals("262-02 LAC ${mask.area(Rat.WCDMA, 0x1234)}", update.find("locationAreaIdentification")!!.value)
        assertEquals("%08x".format(mask.temporary(0xAABBCCDD, 32)), update.find("tmsi")!!.value)
    }

    /** A made-up NAI and a PDU session establishment request that carries it in its SM PDU DN request container. */
    private val nai = "alice.smith@corp-vpn.example"
    private val dnRequest = "2e 05 01 c1 ffff 91 a1 39 %02x %s".format(nai.length, nai.toByteArray().joinToString("") { "%02x".format(it) })

    /** True if [message] still holds the NAI, as text anywhere in it. */
    private fun holdsNai(message: ByteArray) = String(message, Charsets.ISO_8859_1).contains(nai)

    @Test
    fun aDataNetworksNameForThePhoneIsEmptied() {
        val alone = bytes(dnRequest)
        val transport = bytes("7e 00 67 01 %04x %s 12 05 81".format(alone.size, dnRequest))
        for (message in listOf(alone, transport)) {
            val tree = masked(message.joinToString("") { "%02x".format(it) }, Kind.NR, uplink = true)
            assertEquals("0".repeat(2 * nai.length), tree.find("smPduDnRequestContainer")!!.find("dnSpecificIdentity")!!.value)
            val copy = message.copyOf()
            assertTrue(NasMask.walk(message, Kind.NR, true, Masking(copy, mask)))
            assertFalse(holdsNai(copy))
            // The copy's own check sees the identity in a message that was not masked.
            val looking = Looking(message, known)
            assertTrue(NasMask.walk(message, Kind.NR, true, looking))
            assertEquals("bytes that were to be empty", looking.found)
        }
    }

    @Test
    fun anUndescribedMessageIsEmptiedWhole() {
        // A relay key request (0x69) whose parameters hold a remote UE's identity.
        val relay = bytes("7e 00 69 01 00 37 10" + "remote-ue@relay.example".toByteArray().joinToString("") { "%02x".format(it) })
        val copy = relay.copyOf()
        assertTrue(NasMask.walk(relay, Kind.NR, true, Masking(copy, mask)))
        assertTrue(copy.drop(3).all { it == 0.toByte() })
    }

    @Test
    fun theSuggestedInterfaceIdentifierIsTheUesAddress() {
        val tree = masked("2e 05 01 c1 ffff 29 09 02 0102030405060708", Kind.NR, uplink = true)
        assertEquals("0000000000000000", tree.find("suggestedInterfaceIdentifier")!!.find("ipv6InterfaceIdentifier")!!.value)
        assertEquals(setOf(0x0102030405060708L), known.interfaces)
    }

    @Test
    fun whatIsNotKnownIsEmptied() {
        // An unknown element, an unknown message, and what follows a truncated message.
        assertEquals("0000", masked("07 44 0f 7d 02 abcd", Kind.LTE).find("element 0x7d")!!.value)
        assertEquals("000000", masked("07 6a aabbcc", Kind.LTE).find("informationElements")!!.value)
        assertEquals(setOf('0'), masked("27 01020304 07 aabbccddee", Kind.LTE).find("ciphered")!!.value!!.toSet())
        val broken = bytes("07 44 0f 5f 01 21 78 00ff 0102")
        assertEquals(6, NasMask.length(broken, Kind.LTE, false))
        assertEquals(7, NasMask.length(bytes("07 44 0f 5f 01 21 a1"), Kind.LTE, false))
        assertFalse(NasMask.walk(bytes("55 01 02"), Kind.LTE, false, Learning(bytes("55 01 02"), known)))
    }

    private fun h(vararg parts: String) = parts.joinToString("").replace(" ", "")
    private fun lv(hex: String) = "%02x".format(h(hex).length / 2) + h(hex)
    private fun lve(hex: String) = "%04x".format(h(hex).length / 2) + h(hex)
    private fun ascii(text: String) = text.toByteArray().joinToString("") { "%02x".format(it) }
    private fun labels(vararg label: String) = label.joinToString("") { lv(ascii(it)) }
    private fun values(node: AsnNode, name: String): List<String?> =
        (if (node.name == name) listOf(node.value) else emptyList()) + node.children.flatMap { values(it, name) }

    @Test
    fun telekomsUrspStaysButWhichSlice() {
        // Telekom.de's URSP is the same for every subscriber, so it stays, except the slice SD (masked everywhere)
        // and app ids other than Android's capabilities.
        val gaming = "04 07 06 67616d696e67"
        val routes = "0036 0012 01 000f $gaming 02 04 83000001 0012 02 000f $gaming 02 04 01000001 000c 03 0009 $gaming"
        val tree = masked(
            "7e 00 68 05 0137 00 01 0133 0131 62f210 012c 04d2" +
                " 0014 01 0011 ff 0001 01 000b 0009 90 0006 02 04 01000001" +
                " 0062 01 005f 01 0024 08 97a498e3fc925c9489860333d06e4e47 12 5052494f524954495a455f4c4154454e4359 $routes" +
                " 0056 01 0053 05 0018 08 4301d21197d942c9b1c2f67583c0f920 06 2a2e36303134 $routes" +
                " 0056 01 0053 02 0018 08 4301d21197d942c9b1c2f67583c0f920 06 382e36303134 $routes",
            Kind.NR,
        )
        assertEquals(listOf("262-01"), values(tree, "plmn"))
        assertEquals(listOf("1234"), values(tree, "upsc"))
        assertEquals(listOf("255", "144", "1", "1", "2", "3", "5", "1", "2", "3", "2", "1", "2", "3"), values(tree, "precedence"))
        assertEquals(listOf("PRIORITIZE_LATENCY", "000000000000", "000000000000"), values(tree, "osAppId"))
        assertEquals(listOf("Android (97a498e3-fc92-5c94-8986-0333d06e4e47)", "4301d211-97d9-42c9-b1c2-f67583c0f920", "4301d211-97d9-42c9-b1c2-f67583c0f920"), values(tree, "osId"))
        assertEquals(List(9) { "gaming" }, values(tree, "dnn"))
        assertEquals(listOf("eMBB · SD 000000") + List(3) { listOf("SST 131 · SD 000000", "eMBB · SD 000000") }.flatten(), values(tree, "sNssai"))
    }

    @Test
    fun aCompanysUrspNamesNobodyNorPlaceNorDay() {
        // A company's rule: its VPN by name, address and port, its app, its DNN, some cells and some hours; plus
        // Wi-Fi networks (ANDSP).
        val rule = lve(
            h(
                "07",
                lve(h("91", lv(labels("vpn", "firma", "de")), "10 0a010203 ffffff00", "50 01bb", "a0", lv(ascii("com.firma.app")))),
                lve(lve(h("01", lve(h("04", lv(labels("firma", "corp")), "40", lv("01 01 62f210 01234567"), "80 6a000000 00000000 6a100000 00000000"))))),
            ),
        )
        val section = lve(h("62f210", lve(h("04d2", lve(h("01", rule)), lve(h("02", "01 0003 aabbcc"))))))
        val tree = masked(h("7e 00 68 05", lve(h("00 01", lve(section)))), Kind.NR)
        assertEquals(
            """
payloadContainer
  procedureTransactionIdentity : 0
  messageType : 0x01 (manage UE policy command)
  uePolicySection
    plmn : 262-01
    upsc : 1234
    urspRule
      precedence : 7
      trafficDescriptor
        destinationFqdn : xxx.xxxxx.de
        ipv4RemoteAddress : 0.0.0.0 mask 0.0.0.0
        remotePort : 443
        osAppId : 00000000000000000000000000
      routeSelectionDescriptor
        precedence : 1
        dnn : xxxxx.xxxx
        locationCriteria : 000000000000000000
        timeWindow : 1970-01-01T00:00:00Z – 1970-01-01T00:00:00Z
    andsp : 000000000000
            """.trimIndent(),
            tree.children.first { it.name == "payloadContainer" }.text(),
        )
    }

    @Test
    fun aRegistrationFromLteKeepsTheSessionItAsksFor() {
        // Security mode complete → NAS message container → registration request → EPS NAS message container →
        // protected attach request → ESM message container: the deepest nesting a real message has.
        val attach = "17 01020304 05  07 41 71 08 29 26 10 21 43 65 87 09 02 e0 e0 0004 02 01 d0 31"
        val registration = "7e 00 41 01 000b f2 62f220 01 0040 c602f1c7 70 001b $attach"
        val tree = masked("7e 00 5e 71 002f $registration", Kind.NR, uplink = true)
        assertEquals("1 (initial request)", tree.find("requestType")!!.value)
        assertEquals("3 (IPv4v6)", tree.find("pdnType")!!.value)
        assertEquals(setOf('0'), tree.find("epsMobileIdentity")!!.find("digits")!!.value!!.toSet())
    }

    @Test
    fun whatADecoderLeavesAsBytesIsEmptiedWhole() {
        fun copy(message: ByteArray, kind: Kind) = message.copyOf().also { assertTrue(NasMask.walk(message, kind, true, Masking(it, mask))) }
        // A 5GMM message as N1 SM information, a NAS message container in a contained message, an attach in an ESM
        // message container.
        assertTrue(copy(NestedNas.sessionTransports(2), Kind.NR).drop(6).all { it == 0.toByte() })
        assertTrue(copy(NestedNas.containers(2), Kind.NR).drop(20).all { it == 0.toByte() })
        assertTrue(copy(NestedNas.attaches(2), Kind.LTE).drop(11).all { it == 0.toByte() })
        NestedNas.onSmallStack {
            for (message in listOf(NestedNas.payloads(2000), NestedNas.sessionTransports(2000), NestedNas.protectedNr(2000), NestedNas.containers(2000))) {
                assertTrue(NasMask.walk(message, Kind.NR, true, Masking(message.copyOf(), mask)))
            }
            for (message in listOf(NestedNas.attaches(2000), NestedNas.protectedLte(2000))) assertTrue(NasMask.walk(message, Kind.LTE, true, Masking(message.copyOf(), mask)))
        }
    }
}
