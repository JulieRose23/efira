package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.asn1.NasCapabilities
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 2G messages from a Pixel 9 (Shannon) on a Telekom.de GSM 900 cell: broadcast, paging, an Immediate Assignment of an
 * EGPRS uplink TBF and the transfer's RLC/MAC control messages. Cell values are as sent; the two TLLIs are replaced.
 */
class GsmTreeTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val decoder = MessageDecoder { error("no schema is read for 2G") }

    private fun rr(body: String, channel: String? = "CCCH", uplink: Boolean = false) =
        decoder.decode(L3Message(1, 0, 1, L3Layer.GSM_RR, uplink, channel, "RR", null, null, null, hex(body)))

    private fun rmac(body: String, uplink: Boolean) =
        decoder.decode(L3Message(1, 0, 1, L3Layer.GSM_RMAC, uplink, null, "RLC/MAC", null, null, null, hex(body)))

    private fun AsnNode.at(vararg path: String): String? {
        var node: AsnNode? = this
        for (name in path) node = node?.children?.firstOrNull { it.name == name }
        return node?.value
    }

    @Test
    fun systemInformation2quaterReadsTheNeighboursAndPriorities() {
        // Telekom.de SI 2quater, instance 3 of 3: Rel-6 and Rel-8 additions, LTE B3 on EARFCN 1275.
        val quater = rr("090607c660048649827de3cbb5402b2b2b2b2b2b2b2b2b", "BCCH")!!
        assertEquals("3", quater.at("si2quaterRestOctets", "index"))
        assertEquals("disabled", quater.at("si2quaterRestOctets", "ccnActive3g"))
        val lte = quater.children.first { it.name == "si2quaterRestOctets" }.children.first { it.name == "priorityAndEutranParameters" }
            .children.first { it.name == "eutranParameters" }.children.first { it.name == "[0]" }
        assertEquals("1275 (75 RB)", lte.at("earfcns"))
        assertEquals("7", lte.at("eutranPriority"))
        assertEquals("-120 dBm", lte.at("eutranQrxlevmin"))
        // Instance 1: a UARFCN and the scrambling codes of its cells (range 1024 coding).
        val fdd = rr("090607c26030aaa510d503784fbdc94112e9f2a7e50943", "BCCH")!!
        val utran = fdd.children.first { it.name == "si2quaterRestOctets" }.children.first { it.name == "neighbourCells3g" }
            .children.first { it.name == "utranFdd" }.children.first()
        assertEquals("10564", utran.at("uarfcn"))
        assertEquals(13, utran.at("scramblingCodes")!!.split(", ").size)
    }

    @Test
    fun radioAccessCapabilityAndBearerCapability() {
        val capability = NasCapabilities.msRadioAccessCapability("msRadioAccessCapability", hex("3ae7432b259662c01000020022fa3198b00400008000"))
        val first = capability.children.first()
        assertEquals("GSM 1800", first.name)
        assertEquals("A5/1, A5/3", first.at("a5"))
        assertEquals("12", first.at("gprsMultislotClass"))
        assertEquals("12", first.at("egprsMultislotClass"))
        assertEquals("GSM E", capability.children[1].name)
        val bearer = NasCapabilities.bearerCapability("bearerCapability", hex("60080402000581"))
        assertEquals("dual rate, full rate preferred", bearer.at("radioChannelRequirement"))
        assertEquals("FR AMR-WB, FR AMR, GSM EFR, GSM FR, HR AMR, GSM HR", bearer.at("speechVersions"))
    }

    @Test
    fun systemInformation3() {
        val tree = rr("49061bccad62f2103727c8001e556544a400004e252b2b", "BCCH")!!
        assertEquals("RR", tree.name)
        assertEquals("18", tree.at("l2PseudoLength"))
        assertEquals("0x1b (System Information Type 3)", tree.at("messageType"))
        assertEquals("52397", tree.at("cellIdentity"))
        assertEquals("262-01 LAC 14119", tree.at("locationAreaIdentification"))
        assertEquals("allowed", tree.at("controlChannelDescription", "attachDetach"))
        assertEquals("1", tree.at("controlChannelDescription", "bsAgBlksRes"))
        assertEquals("2", tree.at("controlChannelDescription", "bsPaMfrms"))
        assertEquals("180 min", tree.at("controlChannelDescription", "t3212"))
        assertEquals("24", tree.at("cellOptions", "radioLinkTimeout"))
        assertEquals("6 dB", tree.at("cellSelectionParameters", "cellReselectHysteresis"))
        assertEquals("5", tree.at("cellSelectionParameters", "msTxpwrMaxCch"))
        assertEquals("1", tree.at("cellSelectionParameters", "neci"))
        assertEquals("-106 dBm", tree.at("cellSelectionParameters", "rxlevAccessMin"))
        assertEquals("4", tree.at("rachControlParameters", "maxRetransmissions"))
        assertEquals("12", tree.at("rachControlParameters", "txInteger"))
        assertEquals("not barred", tree.at("rachControlParameters", "cellBarAccess"))
        assertEquals("none", tree.at("rachControlParameters", "barredAccessClasses"))
        // Rest octets: no selection parameters, power offset 0, GPRS indicator with the RA colour.
        assertNull(tree.at("si3RestOctets", "cellReselectOffset"))
        assertEquals("0 dB", tree.at("si3RestOctets", "powerOffset"))
        assertEquals("not available", tree.at("si3RestOctets", "si2terIndicator"))
        assertEquals("allowed", tree.at("si3RestOctets", "earlyClassmarkSending"))
        assertEquals("1", tree.at("si3RestOctets", "gprsRaColour"))
        assertEquals("BCCH Norm", tree.at("si3RestOctets", "si13Position"))
        assertEquals("BCCH Norm", tree.at("si3RestOctets", "si2quaterPosition"))
    }

    @Test
    fun systemInformation13() {
        val tree = rr("090600c000581f654a12a53b5196db2b2b2b2b2b2b2b2b", "BCCH")!!
        assertEquals("4", tree.at("si13RestOctets", "bcchChangeMark"))
        assertEquals("1", tree.at("si13RestOctets", "rac"))
        assertEquals("NC0", tree.at("si13RestOctets", "networkControlOrder"))
        assertEquals("I", tree.at("si13RestOctets", "gprsCellOptions", "nmo"))
        assertEquals("2000 ms", tree.at("si13RestOctets", "gprsCellOptions", "t3168"))
        assertEquals("200 ms", tree.at("si13RestOctets", "gprsCellOptions", "t3192"))
        assertEquals("10", tree.at("si13RestOctets", "gprsCellOptions", "bsCvMax"))
        assertEquals("supported", tree.at("si13RestOctets", "gprsCellOptions", "extension", "egprs"))
        assertEquals("EGPRS packet channel request", tree.at("si13RestOctets", "gprsCellOptions", "extension", "egprsPacketChannelRequest"))
        assertNotNull(tree.at("si13RestOctets", "gprsPowerControlParameters", "alpha"))
    }

    @Test
    fun theChannelLists() {
        // SI 1: the cell allocation as bit map 0; SI 2: the neighbours' BCCH channels.
        val allocation = rr("55061900000000000002000100000000000000a400002b", "BCCH")!!
        assertEquals("bit map 0", allocation.at("cellChannelDescription", "format"))
        // The serving channel and the one the packet channels use (the GPRS bursts' ARFCN).
        assertEquals("57, 74", allocation.at("cellChannelDescription", "arfcns"))
        val neighbours = rr("59061a08000000000000e4a8380000000000008fa40000", "BCCH")!!
        assertEquals("bit map 0", neighbours.at("bcchFrequencyList", "format"))
        // All neighbours the modem measured on this cell are in the list.
        assertEquals("52, 53, 54, 60, 62, 64, 67, 70, 71, 72, 124", neighbours.at("bcchFrequencyList", "arfcns"))
        assertEquals("0, 1, 2, 3, 7", neighbours.at("nccPermitted"))
    }

    @Test
    fun pagingWithoutAnIdentity() {
        // Network filler: a page with no identity.
        val tree = rr("1506210001f02b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b")!!
        assertEquals("0x21 (Paging Request Type 1)", tree.at("messageType"))
        assertEquals("normal paging", tree.at("pageMode"))
        assertEquals("any channel", tree.at("channelNeeded1"))
        assertEquals("no identity", tree.at("mobileIdentity1"))
        assertEquals("paging for RR connection", tree.at("p1RestOctets", "packetPageIndication1"))
    }

    @Test
    fun anImmediateAssignmentOfAnEgprsUplinkTbf() {
        val tree = rr("2d063f100d204a7f914a010040b708a096748b2b2b2b2b")!!
        assertEquals("a TBF", tree.at("assigns"))
        assertEquals("5", tree.at("packetChannelDescription", "timeslot"))
        assertEquals("74", tree.at("packetChannelDescription", "arfcn"))
        assertEquals("0x7f", tree.at("requestReference", "randomAccess"))
        assertEquals("1", tree.at("timingAdvance"))
        assertEquals("none", tree.at("mobileAllocation"))
        val assigned = arrayOf("iaRestOctets", "egprsPacketUplinkAssignment")
        assertEquals("23", tree.at(*assigned, "tfiAssignment"))
        assertEquals("dynamic", tree.at(*assigned, "allocation"))
        assertEquals("1", tree.at(*assigned, "usf"))
        assertEquals("MCS-6", tree.at(*assigned, "egprsChannelCodingCommand"))
        assertEquals("192", tree.at(*assigned, "egprsWindowSize"))
        assertEquals("0.6", tree.at(*assigned, "alpha"))
        assertEquals("28 dB", tree.at(*assigned, "gamma"))
        assertEquals("2", tree.at(*assigned, "timingAdvanceIndex"))
    }

    /** Channel list range formats (TS 44.018 Annex J), on lists encoded by its rules. */
    @Test
    fun theRangeFormatsOfAChannelList() {
        // 1024 range: W(1) = 512 alone is ARFCN 512; with F0, ARFCN 0 too.
        val wide = ByteArray(16)
        wide[0] = (0x80 or 0x04 or (512 shr 8)).toByte()
        wide[1] = (512 and 0xFF).toByte()
        assertEquals("1024 range" to listOf(0, 512), com.efira.app.modem.asn1.GsmRrTree.arfcns(wide))
        // Variable bit map from ARFCN 600: the origin itself, then 601 and 608.
        val map = ByteArray(16)
        map[0] = (0x8E or (600 shr 9)).toByte()
        map[1] = ((600 shr 1) and 0xFF).toByte()
        map[2] = (((600 and 1) shl 7) or 0x40 or 0x00).toByte()
        map[3] = 0x80.toByte()
        assertEquals("variable bit map" to listOf(600, 601, 608), com.efira.app.modem.asn1.GsmRrTree.arfcns(map))
        // 128 range from ARFCN 10: W(1) = 64 is the origin + 64; W(2) = 32 is its left child:
        // (32 + 64 − 64 − 1) mod 127 + 1 = 32.
        val narrow = ByteArray(16)
        narrow[0] = 0x8C.toByte()
        narrow[1] = (10 shr 1).toByte()
        narrow[2] = (((10 and 1) shl 7) or 64).toByte()
        narrow[3] = (32 shl 2).toByte()
        assertEquals("128 range" to listOf(10, 74, 42), com.efira.app.modem.asn1.GsmRrTree.arfcns(narrow))
    }

    @Test
    fun aChannelRequest() {
        val tree = rr("7f", "RACH", uplink = true)!!
        assertEquals("Channel Request", tree.at("messageType"))
        assertEquals("0x7f", tree.at("randomAccess"))
    }

    /** The 11-bit request's kinds (TS 44.060 §11.2.5a), high octet first; an acknowledgement as an access burst. */
    @Test
    fun aPacketChannelRequest() {
        fun asked(bits: String) = rr("%04x".format(bits.replace(" ", "").toInt(2)), "RACH", uplink = true)!!
        val signalling = asked("110011 10010")
        assertEquals("EGPRS Packet Channel Request", signalling.at("messageType"))
        assertEquals("0x672 Signalling null", "${signalling.at("randomAccess")} ${signalling.at("establishmentCause")} ${signalling.at("multislotClass")}")
        val transfer = asked("0 01010 01 011")
        assertEquals("One Phase Packet Access 10", "${transfer.at("establishmentCause")} ${transfer.at("multislotClass")}")
        assertEquals(
            listOf("Two Phase Packet Access", "One Phase Packet Access", "Dedicated Channel", "Emergency Call", "Two Phase Packet Access", "Signalling", "Reserved"),
            listOf("110000 01 000", "101 001 01 000", "110110 00000", "110111 00000", "111000 00 000", "111001 00000", "100 001 01 000").map { asked(it).at("establishmentCause") },
        )
        val burst = rmac("7f", uplink = true)!!
        assertEquals("Packet Control Acknowledgement 3", "${burst.at("messageType")} ${burst.at("ctrlAck")}")
    }

    @Test
    fun theTransfersControlMessages() {
        // The network acknowledges uplink TFI 23 and commands MCS-6.
        val ack = rmac("242f152000000002c0b843d8020b2b2b2b2b2b2b2b2b", uplink = false)!!
        assertEquals("RLC/MAC", ack.name)
        assertEquals("0x09 (Packet Uplink Ack/Nack)", ack.at("messageType"))
        assertEquals("23", ack.at("uplinkTfi"))
        assertEquals("MCS-6", ack.at("egprsChannelCodingCommand"))
        assertNotNull(ack.at("egprsAckNackDescription", "startingSequenceNumber"))

        // A downlink TBF for the phone that holds uplink TFI 23: timeslots 5 – 7.
        val down = rmac("08170022552095e8c4032b2b2b2b2b2b2b2b2b2b2b2b", uplink = false)!!
        assertEquals("uplink TFI 23", down.at("globalTfi"))
        assertEquals("acknowledged", down.at("rlcMode"))
        assertEquals("5", down.at("timeslotAllocation"))
        assertEquals("74", down.at("frequencyParameters", "arfcn"))
        assertEquals("29", down.at("downlinkTfiAssignment"))
        assertEquals("128", down.at("egprsWindowSize"))

        // The reconfigure that widened the windows.
        val changed = rmac("1c7b0aaa61cdcc3df41e41280b012e872b2b2b2b2b2b", uplink = false)!!
        assertEquals("0x07 (Packet Timeslot Reconfigure)", changed.at("messageType"))
        assertEquals("downlink TFI 29", changed.at("globalTfi"))
        assertEquals("MCS-6", changed.at("egprsChannelCodingCommand"))
        assertEquals("384", changed.at("downlinkEgprsWindowSize"))
        assertEquals("256", changed.at("uplinkEgprsWindowSize"))
        assertEquals("5, 6, 7", changed.at("downlinkTimeslotAllocation"))
        assertEquals("28 dB", changed.at("dynamicAllocation", "gammaTn6"))

        // An uplink TBF for the phone on downlink TFI 29: MCS-5, window, channel and per-timeslot USFs.
        val up = rmac("283d82080e6482523d2c04b82b2b2b2b2b2b2b2b2b2b", uplink = false)!!
        assertEquals("downlink TFI 29", up.at("globalTfi"))
        assertEquals("MCS-5", up.at("egprsChannelCodingCommand"))
        assertEquals("192", up.at("egprsWindowSize"))
        assertEquals("12", up.at("timingAdvanceIndex"))
        assertEquals("74", up.at("frequencyParameters", "arfcn"))
        assertNotNull(up.at("dynamicAllocation", "usfGranularity"))
        assertNull(up.at("rest"))

        // The phone's downlink acknowledgement with its measurements.
        val own = rmac("23abff1021fc010acacacacacacacacacacacacacaca", uplink = true)!!
        assertEquals("0x08 (EGPRS Packet Downlink Ack/Nack)", own.at("messageType"))
        assertEquals("29", own.at("downlinkTfi"))
        assertEquals("31", own.at("egprsChannelQualityReport", "pskMeanBep"))
        assertEquals("34", own.at("egprsChannelQualityReport", "cValue"))

        // A dummy block, a release, a polling request: no leftover "rest".
        for (plain in listOf("94e6f7ab2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b", "2007132b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b", "107c2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b")) {
            assertNull(rmac(plain, uplink = false)!!.at("rest"))
        }
        // Snapdragon logs end the phone's messages with a zero octet: read up to the filler wherever it starts in an
        // octet. Here, interference the phone measured on timeslots 4–7.
        val request = rmac("140c0200172a06f7bd8b2b2b2b2b2b2b2b2b2b2b2b2b00", uplink = true)!!
        assertEquals("0x05 (Packet Resource Request)", request.at("messageType"))
        assertEquals("uplink TFI 3", request.at("globalTfi"))
        assertEquals("11", request.at("channelRequestDescription", "rlcOctetCount"))
        assertEquals("11", request.at("iLevelTn4"))
        assertEquals("11", request.at("iLevelTn7"))
        assertNull(request.at("rest"))

        // PSI 13 carries what SI 13 does.
        assertEquals("1", rmac("dc8000b03eca94254a76a32deb2b2b2b2b2b2b2b2b2b", uplink = false)!!.at("rac"))
    }

    @Test
    fun systemInformation6sRestOctetsRead() {
        // Made-up cell and area; real rest octets: DTM with RAC 1, band 1800, GPRS power cap level 0.
        val si6 = rr("061e 0001 00f110 0001 99 fe 0022032b2b2b2b", "SACCH")!!
        assertEquals("supported", si6.at("si6RestOctets", "dtmSupport"))
        assertEquals("1", si6.at("si6RestOctets", "rac"))
        assertEquals("up to 5 LAPDm frames", si6.at("si6RestOctets", "maxLapdm"))
        assertEquals("1800", si6.at("si6RestOctets", "bandIndicator"))
        assertEquals("0", si6.at("si6RestOctets", "gprsMsTxpwrMaxCch"))
    }

    @Test
    fun packetSiStatusListsTheSystemInformationHeld() {
        // SI 1, 3 and 2 held; SI 2ter and 2quater complete (change marks 3 and 7); SI 4 not yet. Read up to the
        // filler: nothing left over.
        val status = rmac("379d19636c6981ee0ff8e00b2b2b2b2b2b2b2b2b2b2b", uplink = true)!!
        assertEquals("downlink TFI 25", status.at("globalTfi"))
        assertEquals("6", status.at("bcchChangeMark"))
        assertEquals("0x19 (System Information Type 1)", status.at("receivedSiMessages", "[0]", "siMessageType"))
        assertEquals("received", status.at("receivedSiMessages", "[0]", "messRec"))
        assertEquals("all instances received", status.at("receivedSiMessages", "[3]", "messRec"))
        assertEquals("3", status.at("receivedSiMessages", "[3]", "sixChangeMark"))
        assertEquals("0x07 (System Information Type 2quater)", status.at("receivedSiMessages", "[4]", "siMessageType"))
        assertEquals("7", status.at("receivedSiMessages", "[4]", "sixChangeMark"))
        assertEquals("0x1c (System Information Type 4)", status.at("receivedSiMessages", "[5]", "siMessageType"))
        assertEquals("supported but not received", status.at("receivedSiMessages", "[5]", "messRec"))
        assertEquals("none", status.at("additionalMsgType"))
        assertNull(status.at("rest"))
    }

    @Test
    fun packetServingCellDataTellsItsContainers() {
        // Made-up: the 3-octet end of an SI from the previous message, then an SI 2quater continued in the next.
        val data = rmac("344601 03 00002b 1f 0712345678 9abcdef0 1122334455", uplink = false)!!
        assertEquals("1", data.at("containerIndex"))
        assertEquals("BCCH", data.at("containers", "[0]", "pd"))
        assertEquals("00002b (ends one begun before)", data.at("containers", "[0]", "containerData"))
        assertEquals("0x07 (System Information Type 2quater)", data.at("containers", "[1]", "messageType"))
        assertEquals("07123456789abcdef01122334455 (goes on in the next message)", data.at("containers", "[1]", "containerData"))
    }

    @Test
    fun packetResourceRequestReadsToItsFiller() {
        // Request on uplink TFI 5: no interference levels, no R99 additions, no leftover bits.
        val request = rmac("14153a00191b000b2b2b2b2b2b2b2b2b2b2b2b2b2b2b00", uplink = true)!!
        assertEquals("uplink TFI 5", request.at("globalTfi"))
        assertEquals("27", request.at("cValue"))
        assertNull(request.at("rest"))
        assertNull(request.at("iLevelTn4"))
    }
}
