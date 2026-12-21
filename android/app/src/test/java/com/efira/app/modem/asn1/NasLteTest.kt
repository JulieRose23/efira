package com.efira.app.modem.asn1

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** LTE NAS decoding on made-up messages in the standard layout (no real subscriber or network identities). */
class NasLteTest {
    private fun bytes(hex: String) = hex.replace(" ", "").let { h -> ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }

    private val guti = "0b f6 52f530 8001 6f 11223344"
    private val bearer = "52 01 c1  01 09  09 08696e7465726e6574  05 01 0a000001  5e 04 fefe6c5a"

    @Test
    fun attachAcceptWithItsBearer() {
        val accept = Nas.lte(bytes("07 42 02 49  06 00 52f530 1234  00 1b $bearer  50 $guti  64 01 01"), uplink = false)!!
        assertEquals("0x42", accept.find("messageType")!!.value)
        assertEquals("2 (combined EPS/IMSI attach)", accept.find("epsAttachResult")!!.value)
        assertEquals("54 min", accept.find("t3412Value")!!.value)
        assertEquals("255-03 TAC 4660", accept.find("taiList")!!.children.single().value)
        val inside = accept.find("esmMessageContainer")!!
        assertEquals("0xc1", inside.find("messageType")!!.value)
        assertEquals("5", inside.find("epsBearerIdentity")!!.value)
        assertEquals("9", inside.find("qci")!!.value)
        assertEquals("internet", inside.find("accessPointName")!!.value)
        assertEquals("10.0.0.1", inside.find("ipv4")!!.value)
        assertEquals("50 Mbps", inside.find("downlink")!!.value)
        assertEquals("32 Mbps", inside.find("uplink")!!.value)
        val identity = accept.find("guti")!!
        assertEquals("255-03", identity.find("plmn")!!.value)
        assertEquals("32769", identity.find("mmeGroupId")!!.value)
        assertEquals("111", identity.find("mmeCode")!!.value)
        assertEquals("11223344", identity.find("m-TMSI")!!.value)
        assertEquals("supported", accept.find("imsVoiceOverPs")!!.value)
    }

    @Test
    fun anSmsOverSgsReadsInsideItsTransport() {
        // Submitted to the short number 888 through a made-up service centre, then refused with RP cause 21.
        val submit = Nas.lte(bytes("07 63 1b  39 01 18  00 19 00 06 91 2143658709  0d 010f038188f8000004d4f29c0e"), uplink = true)!!.find("nasMessageContainer")!!
        assertEquals("0x01 (CP-Data)", submit.find("messageType")!!.value)
        assertEquals("0 (RP-DATA, MS to network)", submit.find("rpMessageType")!!.value)
        assertEquals("1234567890", submit.find("rpDestinationAddress")!!.find("digits")!!.value)
        assertEquals("Test", submit.find("tpdu")!!.find("text")!!.value)
        val error = Nas.lte(bytes("07 62 07  b9 01 04 05 19 01 15"), uplink = false)!!.find("nasMessageContainer")!!
        assertEquals("5 (RP-ERROR, network to MS)", error.find("rpMessageType")!!.value)
        assertEquals("21 (short message transfer rejected)", error.find("rpCause")!!.value)
        assertEquals("0x04 (CP-Ack)", Nas.lte(bytes("07 62 02  b9 04"), uplink = false)!!.find("nasMessageContainer")!!.find("messageType")!!.value)
        // Anything but an SMS stays bytes.
        assertEquals("1122", Nas.lte(bytes("07 63 02  11 22"), uplink = true)!!.find("nasMessageContainer")!!.value)
    }

    @Test
    fun networkNameAndTime() {
        val information = Nas.lte(bytes("07 61  43 08 81 6f19a805229701  46 40  47 62113100557340  49 01 00"))!!
        assertEquals("o2 - de", information.find("fullNameForNetwork")!!.value)
        assertEquals("UTC+1", information.find("localTimeZone")!!.value)
        assertEquals("2026-11-13 00:55:37 UTC+1", information.find("universalTimeAndLocalTimeZone")!!.value)
        assertEquals("no adjustment", information.find("networkDaylightSavingTime")!!.value)
    }

    @Test
    fun attachRequestNamesWhatTheUeAsksFor() {
        val request = Nas.lte(bytes("07 41 52  $guti  02 f070  00 05 0201d031d1  52 52f530 1234  5d 01 03"), uplink = true)!!
        assertEquals("2 (combined EPS/IMSI attach)", request.find("epsAttachType")!!.value)
        assertEquals("5", request.find("nasKeySetIdentifier")!!.value)
        assertEquals("EEA0, 128-EEA1, 128-EEA2, 128-EEA3", request.find("eea")!!.value)
        assertEquals("128-EIA1, 128-EIA2, 128-EIA3", request.find("eia")!!.value)
        val inside = request.find("esmMessageContainer")!!
        assertEquals("1 (initial request)", inside.find("requestType")!!.value)
        assertEquals("3 (IPv4v6)", inside.find("pdnType")!!.value)
        assertEquals("1", inside.find("esmInformationTransferFlag")!!.value)
        assertEquals("255-03 TAC 4660", request.find("lastVisitedRegisteredTai")!!.value)
        assertEquals("IMS PS voice preferred", request.find("voiceDomainPreference")!!.children.first { it.name == "voiceDomainPreference" }.value)
    }

    @Test
    fun aDetachReadsByItsDirection() {
        val fromUe = Nas.lte(bytes("07 45 3b $guti"), uplink = true)!!
        assertEquals("combined EPS/IMSI detach, switch off", fromUe.find("detachType")!!.value)
        assertEquals("3", fromUe.find("nasKeySetIdentifier")!!.value)
        assertNotNull(fromUe.find("epsMobileIdentity"))
        val fromNetwork = Nas.lte(bytes("07 45 01 53 0a"), uplink = false)!!
        assertEquals("1 (re-attach required)", fromNetwork.find("detachType")!!.value)
        assertEquals("10 (implicitly detached)", fromNetwork.find("emmCause")!!.value)
        assertNull(fromNetwork.find("epsMobileIdentity"))
    }

    @Test
    fun trackingAreaUpdate() {
        val accept = Nas.lte(bytes("07 49 01  5a 49  54 06 00 52f530 1234  57 02 2000  64 01 00"), uplink = false)!!
        assertEquals("1 (combined TA/LA updated)", accept.find("epsUpdateResult")!!.value)
        assertEquals("54 min", accept.find("t3412Value")!!.value)
        assertEquals("255-03 TAC 4660", accept.find("taiList")!!.children.single().value)
        assertEquals("EBI 5", accept.find("epsBearerContextStatus")!!.value)
        assertEquals("not supported", accept.find("imsVoiceOverPs")!!.value)
        assertEquals("15 (no suitable cells in tracking area)", Nas.lte(bytes("07 4b 0f"))!!.find("emmCause")!!.value)
    }

    @Test
    fun securityAndTheShortServiceRequest() {
        val command = Nas.lte(bytes("07 5d 22 04 02 f070 c1"), uplink = false)!!
        assertEquals("EEA2", command.find("ciphering")!!.value)
        assertEquals("EIA2", command.find("integrity")!!.value)
        assertEquals("4", command.find("nasKeySetIdentifier")!!.value)
        assertEquals("1", command.find("imeisvRequest")!!.value)
        val service = Nas.lte(bytes("c7 8a 1234"), uplink = true)!!
        assertEquals("service request", service.find("securityHeaderType")!!.value)
        assertEquals("4", service.find("nasKeySetIdentifier")!!.value)
        assertEquals("10", service.find("sequenceNumber")!!.value)
    }

    @Test
    fun whatIsNotInTheTableIsShownAndSkipped() {
        // An element unknown to the table (0x7f, three octets), then a known one.
        val odd = Nas.lte(bytes("07 49 00  7f 03 aabbcc  5a 21"), uplink = false)!!
        assertEquals("aabbcc", odd.find("element 0x7f")!!.value)
        assertEquals("1 min", odd.find("t3412Value")!!.value)
        // An unknown message type keeps its bytes.
        assertEquals("0102", Nas.lte(bytes("07 6f 0102"))!!.find("informationElements")!!.value)
        // Truncated inside an element: the fields before it stay.
        assertEquals("0x42", Nas.lte(bytes("07 42 02 49 06 00 52"))!!.find("messageType")!!.value)
    }

    @Test
    fun aDedicatedBearersRatesAndFiltersRead() {
        // A voice bearer (made-up address and ports): QCI 1 at 53 kbps, extended rates 100 / 50 Mbps, one UDP filter.
        val tft = "21 31 01 1a 3011 21 20010db8000000000000000000000001 80 501f90 40c35a"
        val activate = Nas.lte(bytes("62 00 c5 05 05 01 35353535 1e $tft 5c 0a 02 0064 0064 02 0032 0032"), uplink = false)!!
        assertEquals("53 Kbps", activate.find("epsQos")!!.find("gbrDownlink")!!.value)
        assertEquals("100 Mbps", activate.find("extendedEpsQos")!!.find("mbrUplink")!!.value)
        assertEquals("50 Mbps", activate.find("extendedEpsQos")!!.find("gbrDownlink")!!.value)
        val template = activate.find("trafficFlowTemplate")!!
        assertEquals("create new TFT", template.find("operation")!!.value)
        assertEquals("2001:db8::1/128", template.find("ipv6RemoteAddress")!!.value)
        assertEquals("50010", template.find("localPort")!!.value)
        // The UE requesting such a bearer itself.
        val request = Nas.lte(bytes("02 01 d4 05 1e $tft 05 01 35353535"), uplink = true)!!
        assertEquals("bidirectional", request.find("trafficFlowAggregate")!!.find("direction")!!.value)
        assertEquals("1", request.find("requiredTrafficFlowQos")!!.find("qci")!!.value)
    }

    @Test
    fun theRestOfTheAttachAfterALoggedEsmMessageReadsAsTheAttachs() {
        // Qualcomm logs the attach accept's ESM message followed by the rest: GUTI, EMM cause #18, feature support.
        val esm = Nas.lte(bytes("$bearer 50 $guti 53 12 64 01 01"), uplink = false)!!
        assertEquals("internet", esm.find("accessPointName")!!.value)
        val rest = esm.find("attachAcceptRest")!!
        assertEquals("11223344", rest.find("guti")!!.find("m-TMSI")!!.value)
        assertEquals("18 (CS domain not available)", rest.find("emmCause")!!.value)
        assertEquals("supported", rest.find("imsVoiceOverPs")!!.value)
        assertNull(esm.children.firstOrNull { it.name.startsWith("element") })
    }

    @Test
    fun theServingPlmnRateControlIsACount() {
        assertEquals("100 PDUs / 6 min", Nas.lte(bytes("$bearer 6e 02 0064"), uplink = false)!!.find("servingPlmnRateControl")!!.value)
        assertEquals("unrestricted", Nas.lte(bytes("$bearer 6e 02 ffff"), uplink = false)!!.find("servingPlmnRateControl")!!.value)
        assertEquals("64", Nas.lte(bytes("$bearer 6e 01 64"), uplink = false)!!.find("servingPlmnRateControl")!!.value)
    }

    @Test
    fun nestingStopsWhereTheSpecificationStops() {
        NestedNas.onSmallStack {
            NasLte.decode(NestedNas.attaches(2000), uplink = true)!!
            NasLte.decode(NestedNas.protectedLte(2000), uplink = true)!!
        }
        // An ESM message container holds an ESM message; a protected message holds a plain one.
        val attaches = NestedNas.attaches(2)
        assertEquals(AsnSchema.hex(attaches.copyOfRange(11, attaches.size)), NasLte.decode(attaches, uplink = true)!!.find("esmMessageContainer")!!.value)
        assertEquals("0xd0", NasLte.decode(NestedNas.attaches(1), uplink = true)!!.find("esmMessageContainer")!!.find("messageType")!!.value)
        val twice = NestedNas.protectedLte(2)
        assertEquals(AsnSchema.hex(twice.copyOfRange(6, twice.size)), NasLte.decode(twice, uplink = true)!!.find("ciphered")!!.value)
        assertEquals("0x52", NasLte.decode(NestedNas.protectedLte(1), uplink = true)!!.find("message")!!.find("messageType")!!.value)
    }
}
