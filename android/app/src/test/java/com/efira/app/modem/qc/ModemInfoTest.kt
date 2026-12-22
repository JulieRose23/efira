package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Modem replies as QMI gives them. The DMS ones are a Snapdragon 750G's own (they name the modem and its software, no
 * SIM). The IMS and SIM ones are made up: no identity here is real.
 */
class ModemInfoTest {
    private fun frame(hex: String) = QmiReply.parse(hexToBytes(hex))

    @Test
    fun theModemDescribesItself() {
        val dms = DmsInfo.of(
            mapOf(
                0x0020 to frame("0240B62000260102040000000000010F0000000000000000000402040405080A100400040000001108000300000000000000120800000000000000000013260002020102B800000000000000B8000000000000000102B800000000000000B800000000000000140200020115110002B800000000000000B800000000000000160B0002010000000001000000001709000200000000000000001801000219110002B800000000000000B8000000000000001A260002010202B800000000000000B80000000000000002B800000000000000B800000000000000001B0200FFFF1C0B0002010000000102000000011D0100021E390002010000000100000006000000FF000000000000000000000000000000020000000100000006000000FF000000000000000000000000000000"),
                0x0021 to frame("0294D521001F00020400000000000115005155414C434F4D4D20494E434F52504F5241544544"),
                0x0023 to frame("02A0F423004E0002040000000000014400322E352E312E63312D312E312D353034312E31382D303132395F313435335F6233353636663735633920203120205B4E6F7620313420323032322031303A30303A30305D"),
                0x002D to frame("02FA3D2D000B000204000000000001010000"),
                0x0051 to frame("02DA5D51003A0202040000000000012000312E312D353034312E31382D303132395F313435335F6233353636663735633910E1010800000000354E50552E46572E322E332D30303034362D42495452415F4E50555F5041434B2D313A62697472612E6E70752E70726F64513A43524D000000003E434453502E56542E322E362D30303438372D42495452412D313A62697472612E636473702E70726F64513A6E6F6E2D70616E67752D706F642D35393135700C00000024564944454F2E5650552E312E322D30303033352D50524F442D313A50524F443A3A43524D0A0000003E414453502E56542E352E362D30303538372D42495452412D313A62697472612E616473702E70726F64513A6E6F6E2D70616E67752D706F642D353931357009000000534D5053532E48492E322E352E312E63312D30303030362D42495452415F47454E5F5041434B2D312E353034312E32323A62697472612E67656E2E70726F64513A6E6F6E2D70616E67752D706F642D35393135700800000034534B51312E3231313030362E3030313A5631342E302E322E302E534A53434E584D0A3A6761756775696E2D757365720A3A454C0A0200000020545A2E58462E352E31302D30303234372D313A53414A41414E4141413A43524D010000003C424F4F542E58462E332E332D30303238352D42495452414C415A2D343A4269747261506B674C41413A6E6F6E2D70616E67752D706F642D3539313570112900322E352E312E63312D312E312D353034312E31382D303132395F313435335F62333536366637356339"),
            ),
        )!!
        assertEquals("QUALCOMM INCORPORATED", dms.manufacturer)
        assertEquals("MPSS.HI.2.5.1.c1-00006-BITRA_GEN_PACK-1.5041.22", dms.firmware)
        assertEquals(listOf("GSM", "UMTS", "LTE", "5G NR"), dms.radios)
        assertEquals(4, dms.dataCapability)
        assertEquals(0, dms.operatingMode)
        assertEquals(listOf("NPU", "CDSP", "VIDEO", "ADSP", "MPSS", "APPS", "TZ", "BOOT"), dms.images.map { it.first })
        assertTrue(dms.revision!!.startsWith("2.5.1.c1-1.1-5041.18"))
    }

    @Test
    fun theLicenseIsThereOrNotOrNotSpokenOf() {
        assertEquals(true, licenseHeld(0))
        assertEquals(false, licenseHeld(7))
        assertNull(licenseHeld(-3))
    }

    @Test
    fun imsNamesRegistrationAndServicesButNotTheAddress() {
        val ims = ImsStatus.of(
            mapOf(
                0x0033 to frame("0234123300070002040000000000"),
                0x0020 to frame("02341220003400020400000000001001000112040002000000140400010000001518007369703a2b303030406578616d706c652e696e76616c6964"),
                0x0021 to frame("023412210038000204000000000010040002000000110400020000001204000000000013040001000000140400000000001604000200000017040001000000"),
            ),
        )!!
        assertEquals(2, ims.registration)
        assertEquals(1, ims.technology)
        assertEquals(ImsService("Voice", 2, 0), ims.services.first { it.name == "Voice" })
        assertEquals(ImsService("SMS", 2, 1), ims.services.first { it.name == "SMS" })
        assertEquals(0, ims.services.first { it.name == "Video" }.status)
        assertEquals(ImsService("UT", 2, 1), ims.services.first { it.name == "UT" })
        assertTrue(ims.toString().none { it == '@' })
    }

    @Test
    fun imsOfAMissingSimIsNothing() {
        assertNull(ImsStatus.of(mapOf(0x0033 to frame("02341233000700020400010046 00".replace(" ", "")))))
    }

    @Test
    fun theSimFilesAreDecoded() {
        val card = listOf(
            frame("02341220001b00020400000000001002009000110c000a0098839099990000000071"),
            frame("02341221002f000204000000000010020090001120001e0061184f10a0000000871002ff33ff01890000010050045553494dffffffff"),
            frame("02341241000f0002040000000000100500043b9f9680"),
        )
        val usim = mapOf(
            ModemInfoReads.EF_IMSI to frame("02341220001a00020400000000001002009000110b000900082955302143658709"),
            ModemInfoReads.EF_AD to frame("02341220001500020400000000001002009000110600040000000002"),
            ModemInfoReads.EF_SPN to frame("02341220002200020400000000001002009000111300110001544553544e4554ffffffffffffffffff"),
            ModemInfoReads.EF_UST to frame("02341220001c00020400000000001002009000110d000b000e00000000000000000010"),
            ModemInfoReads.EF_OPLMNWACT to frame("023412200020000204000000000010020090001111000f0062f220c08062f2304800ffffffffff"),
            ModemInfoReads.EF_FPLMN to frame("02341220001700020400000000001002009000110800060052f510ffffff"),
            ModemInfoReads.EF_EHPLMN to frame("02341220001400020400000000001002009000110500030052f530"),
        )
        val sim = SimFiles.of(card, usim)!!
        assertEquals("89380999990000000017", sim.iccid)
        assertEquals("3B9F9680", sim.atr)
        assertEquals("USIM", sim.apps.single().kind)
        assertEquals("USIM", sim.apps.single().label)
        assertEquals("255031234567890", sim.imsi)
        assertEquals(SimPlmn("255", "03"), sim.home)
        assertEquals("TESTNET", sim.spn)
        assertEquals(setOf(2, 3, 4, 85), sim.services)
        assertEquals(listOf(SimPlmn("262", "02", listOf("UMTS", "LTE", "GSM")), SimPlmn("262", "03", listOf("LTE", "NR"))), sim.oplmn)
        assertEquals(listOf(SimPlmn("255", "01")), sim.fplmn)
        assertEquals(listOf(SimPlmn("255", "03")), sim.ehplmn)
    }

    @Test
    fun everySimServiceHasAName() {
        // TS 31.102 V20.1.0 ends at 152; a number without a name would show as a dash.
        assertEquals((1..152).toList(), SimFiles.SERVICE_NAMES.keys.toList())
        assertTrue(SimFiles.SERVICE_NAMES.values.none { it.isBlank() })
    }

    @Test
    fun theEmergencyCodesAreDecoded() {
        val records = listOf(
            // 112 named "Notruf" in the GSM alphabet, for police, ambulance and fire brigade.
            "11F2FF 4E6F74727566FFFFFFFF 07",
            // 110 without a name, for police.
            "11F0FF FFFFFFFFFFFFFFFFFFFF 01",
            // 166 named in UCS2 from base 0x0380 ("Ασθενοφόρο"), for ambulance.
            "61F6FF 810A07 91C3B8B5BDBFC6CCC1BF 02",
            // Unused.
            "FFFFFF FFFFFFFFFFFFFFFFFFFF FF",
            // 911, category never written.
            "19F1FF FFFFFFFFFFFFFFFFFFFF FF",
            // A GSM SIM's bare code.
            "99F9FF",
        ).map { hexToBytes(it.replace(" ", "")) }
        val codes = SimFiles.emergencyNumbers(records)
        assertEquals(
            listOf(
                SimEmergencyNumber("112", "Notruf", 7), SimEmergencyNumber("110", null, 1), SimEmergencyNumber("166", "Ασθενοφόρο", 2),
                SimEmergencyNumber("911", null, null), SimEmergencyNumber("999", null, null),
            ),
            codes,
        )
        assertEquals(listOf("police", "ambulance", "fire brigade"), codes.first().services)
        assertEquals(listOf("all services"), SimEmergencyNumber("112", null, 0x1F).services)
        // UCS2 in full, then FFFF filler.
        assertEquals("Äb", SimFiles.alpha(hexToBytes("8000C40062FFFF")))
        // Over QMI: READ RECORD answers, the second past the file's last record.
        val read = SimFiles.of(
            listOf(frame("02341220001b00020400000000001002009000110c000a0098839099990000000071")),
            emptyMap(),
            listOf(frame("02341221001500020400000000001002009000110600040011f2ff01"), frame("0234122100070002040001001a00")),
        )!!
        assertEquals(listOf(SimEmergencyNumber("112", null, 1)), read.emergency)
    }

    @Test
    fun theRequestsAskTheRightSession() {
        // SIM 2's USIM through the secondary provisioning session, path 3F00/7FFF, the whole file.
        assertEquals("0B:0020:0102000200020700076f04003fff7f03040000000000", ModemInfoReads.readUsim(1, ModemInfoReads.EF_IMSI))
        assertEquals("21:0033:10040001000000", ModemInfoReads.ims(1).first())
    }

    @Test
    fun theSuciFileIsDecoded() {
        // Two P-256 keys (65 bytes each) make the key list longer than 127 bytes: a two-byte length (81 8C).
        val key = "41 04" + " 11".repeat(64)
        val file = hexToBytes(("A0 06 02 01 02 02 00 00 A1 81 8C 80 01 03 81 $key 80 01 07 81 $key FF FF").replace(" ", ""))
        assertEquals(listOf(SuciScheme(2, 3), SuciScheme(2, 7), SuciScheme(0, null)), SimFiles.suciSchemes(file))
        // Never written.
        assertNull(SimFiles.suciSchemes(hexToBytes("FFFFFFFFFFFF")))
    }

    @Test
    fun suciFollowsTheServicesAndTheSchemes() {
        fun sim(services: Set<Int>, suci: String?, routing: String? = null): SimFiles {
            val files = buildMap<Int, ByteArray?> {
                put(ModemInfoReads.EF_IMSI, hexToBytes("082955302143658709"))
                put(ModemInfoReads.EF_UST, ByteArray(16).also { ust -> for (n in services) ust[(n - 1) / 8] = (ust[(n - 1) / 8].toInt() or (1 shl ((n - 1) % 8))).toByte() })
                suci?.let { put(ModemInfoReads.EF_SUCI_CALC_INFO, hexToBytes(it)) }
                routing?.let { put(ModemInfoReads.EF_ROUTING_INDICATOR, hexToBytes(it)) }
            }
            return SimFiles.ofContents(null, emptyList(), null, files)!!
        }
        sim(setOf(85), null).let { assertEquals(Suci.OFF, it.suci); assertEquals(false, it.suciConcealed) }
        // The phone calculates with Profile A, key 10; routing indicator "0" padded with F.
        sim(setOf(124), "A0020101A10580010A8100", "F0FFFFFF").let {
            assertEquals(Suci.BY_PHONE, it.suci)
            assertEquals(true, it.suciConcealed)
            assertEquals(listOf(SuciScheme(1, 10)), it.suciSchemes)
            assertEquals("0", it.routingIndicator)
        }
        // SUCI on, but the card's first choice is the null scheme; an empty list is the same.
        assertEquals(false, sim(setOf(124), "A0020000").suciConcealed)
        assertEquals(false, sim(setOf(124), "A000").suciConcealed)
        // The SIM calculates and keeps its file from the phone: who is known, the scheme isn't.
        sim(setOf(124, 125), null, "2143").let {
            assertEquals(Suci.BY_SIM, it.suci)
            assertNull(it.suciConcealed)
            assertEquals("1234", it.routingIndicator)
        }
    }

    @Test
    fun aFiveGsFileIsReadUnderItsDirectory() {
        assertEquals(
            "0B:0020:0102000000020900074f06003fff7fc05f03040000000000",
            ModemInfoReads.readUsim(0, ModemInfoReads.EF_SUCI_CALC_INFO, listOf(ModemInfoReads.DF_5GS)),
        )
    }

    @Test
    fun theCardsOwnSuciIsRead() {
        val sent = ArrayList<String>()
        // 61 0D: the answer waits for GET RESPONSE; it holds the null scheme (key identifier 0, the number in clear).
        val scheme = SimFiles.cardSuci { cla, ins, p1, p2, p3 ->
            sent += "%02X %02X %02X %02X %02X".format(cla, ins, p1, p2, p3)
            hexToBytes(if (ins == 0x78) "610D" else "A10C0162F230F0FF000021436587" + "9000")
        }
        assertEquals(SuciScheme(0, null), scheme)
        assertEquals(listOf("80 78 00 01 00", "00 C0 00 00 0D"), sent)
        // A card that calculates nothing itself refuses: conditions of use not satisfied.
        assertNull(SimFiles.cardSuci { _, _, _, _, _ -> hexToBytes("6985") })
        // Only the IMSI form is read (SUPI format 1, a network specific identifier, is not).
        assertNull(SimFiles.identityScheme(hexToBytes("A10B1162F230F0FF0105AABBCC")))
    }
}
