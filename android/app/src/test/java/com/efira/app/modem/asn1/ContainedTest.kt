package com.efira.app.modem.asn1

import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * OCTET STRING (CONTAINING …) fields decoded in place, and 3G NAS system information. UPER-encoded from
 * synthetic values (PLMN 001-01, cell 0x0010203, TAC 258, LAC 258).
 */
class ContainedTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun anLteSib1sLateExtensionReads() {
        // SIB1 of a band 66 cell: 64 in the Rel-8 field, B4 as an additional band, 66 in the Rel-9 extension.
        val message = L3Message(1, 1, 1, L3Layer.LTE_RRC, false, "BCCH-DL-SCH", "System Information Block Type 1", null, null, null, bytes("484004030102001020381bf01050c0780e0080"), "BCCH-DL-SCH-Message")
        val sib1 = decoder.decode(message)!!.find("systemInformationBlockType1")!!
        val late = sib1.find("lateNonCriticalExtension")!!
        assertNull(late.value)
        assertEquals(listOf("4"), late.find("multiBandInfoList")!!.children.map { it.value })
        // The field the SIB1 facts take the band from.
        assertEquals("66", sib1.find("freqBandIndicator-v9e0")!!.value)
    }

    @Test
    fun threeGsNasSystemInformationReads() {
        // SIB1: LAC 258; CS: T3212 of 10 decihours, attach allowed; PS: RAC 5, network mode I.
        val message = L3Message(1, 1, 1, L3Layer.UMTS_RRC, false, null, "SysInfoType 1", null, null, null, bytes("040409085009105000"))
        val sib1 = decoder.decode(message)!!
        assertEquals("258", sib1.find("cn-CommonGSM-MAP-NAS-SysInfo")!!.find("lac")!!.value)
        val (cs, ps) = sib1.find("cn-DomainSysInfoList")!!.children.map { it.find("gsm-MAP")!! }
        assertEquals("60 min", cs.find("t3212")!!.value)
        assertEquals("IMSI attach and detach allowed", cs.find("att")!!.value)
        assertEquals("5", ps.find("rac")!!.value)
        assertEquals("I", ps.find("networkModeOfOperation")!!.value)
    }

    @Test
    fun anUnnamed3gExtensionBlockReadsByItsContents() {
        // Two blocks an SDX55 logged as block 31: an 11bis (neighbours on 10638 and 10687) and a 19 (priorities).
        fun block(hex: String) = L3Message(1, 1, 1, L3Layer.UMTS_RRC, false, "BCCH-BCH", com.efira.app.modem.qc.L3.UMTS_EXTENSION_SIB, null, null, null, bytes(hex))
        val sib11bis = decoder.decode(block("8685298e284d268094df941e934010a9b53a332e8368a9b50a332552b8a9b53a332c43a8"))!!
        assertEquals("SysInfoType11bis", sib11bis.name)
        assertEquals(listOf("10638", "10687"), sib11bis.find("newInterFreqCellList")!!.children.map { it.find("uarfcn-DL")!!.value })
        val sib19 = decoder.decode(block("650001c0b4ce0c73e0b22b8631b05f45c318d86309b21088e424242400"))!!
        assertEquals("SysInfoType19", sib19.name)
        assertEquals("2", sib19.find("utra-ServingCell")!!.find("priority")!!.value)
        // A real SDX55 block 31 SIB19 whose 149-bit body leaves three non-zero spare bits (111) in the last octet.
        val sib19Tail = decoder.decode(block("613de80064a51090352314424181f6514b8097"))!!
        assertEquals("SysInfoType19", sib19Tail.name)
        assertEquals(listOf("100", "3400", "6175"), sib19Tail.find("eutra-FrequencyAndPriorityInfoList")!!.children.map { it.find("earfcn")!!.value })
        // A real block 31 SIB19 whose leading bits also happen to parse as TD-SCDMA LCR SysInfoType11bis must decode as SIB19.
        val sib19Ambig = decoder.decode(block("64000141a2d78e602068b986301127a3a50c010000"))!!
        assertEquals("SysInfoType19", sib19Ambig.name)
        assertEquals(listOf("3350", "1675", "9460"), sib19Ambig.find("eutra-FrequencyAndPriorityInfoList")!!.children.map { it.find("earfcn")!!.value })
        // Bytes no extension type reads to their end: nothing.
        assertNull(decoder.decode(block("ffffffffffffffffffff")))
    }

    @Test
    fun aPagingResponseIn3gReadsAsRr() {
        // An Initial Direct Transfer (synthetic TMSI 00000001 and IDNNS) answering a CS paging.
        val message = L3Message(1, 1, 1, L3Layer.UMTS_RRC, true, "UL-DCCH", "Initial Direct Transfer", null, null, null, bytes("14000100603138101ab8c4d02fa000000008"))
        val nas = decoder.decode(message)!!.find("nas-Message")!!
        assertNull(nas.value)
        assertEquals("0x27 (Paging Response)", nas.find("messageType")!!.value)
        assertEquals("2", nas.find("cipheringKeySequenceNumber")!!.value)
    }

    @Test
    fun aSegmentOfA3gBlockStaysBits() {
        // The last segment of a SIB 1 split in two (synthetic bits): not a whole SIB 1, so not decoded.
        val message = L3Message(1, 1, 1, L3Layer.UMTS_RRC, false, "BCCH-BCH", "System Information-BCH", null, null, null, bytes("02a6102489a1280108"))
        val tree = decoder.decode(message)!!
        assertEquals("1", tree.find("segmentIndex")!!.value)
        assertNull(tree.find("cn-CommonGSM-MAP-NAS-SysInfo"))
        assertEquals(true, tree.find("sib-Data-variable")!!.value?.isNotEmpty())
    }

    @Test
    fun a3gSystemInformationContainerExpandsItsSibs() {
        // Real 0x412F channel 0x8A System Information Container (136-byte UPER PDU after the 0x44 block-type byte), its
        // LAC and cell identity replaced.
        val pdu = bytes(
            "0041c4240192b86e03d0d858449c464604004f92468427802440c0420fc66ce0068953610f004a0a1b2c310b6b4023030020cafffffab088012a80d03a00ff03fffc1210f0290c0a8018000c8df2b15e6107f000003f5bca67032024789016640802008800c0445cac401ac2409b202018022198007886016db1a004308940b23085e8000c050000",
        )
        val message = L3Message(1, 1, 1, L3Layer.UMTS_RRC, false, null, "System Information Container", null, 215, 10687, pdu)
        val tree = decoder.decode(message)!!
        assertEquals("System-Information-Container", tree.name)
        fun part(name: String) = tree.children.first { it.name == name }
        assertEquals(listOf("4", "2", "4"), part("mib").find("mcc")!!.children.map { it.value })
        assertEquals(listOf("0", "3"), part("mib").find("mnc")!!.children.map { it.value })
        assertEquals("9320", part("sysInfoType1").find("cn-CommonGSM-MAP-NAS-SysInfo")!!.find("lac")!!.value)
        assertEquals("-18", part("sysInfoType3").find("q-QualMin")!!.value)
        assertEquals("33", part("sysInfoType5").find("primaryCPICH-TX-Power")!!.value)
        assertEquals("-105", part("sysInfoType7").find("ul-Interference")!!.value)
        // Also decodes when a leading block-type tag 0x44 (68) was not stripped before MessageDecoder.
        val tagged = L3Message(1, 1, 1, L3Layer.UMTS_RRC, false, null, "System Information Container", null, 215, 10687, byteArrayOf(68) + pdu)
        assertEquals("System-Information-Container", decoder.decode(tagged)!!.name)
    }

    @Test
    fun cellUpdateConfirmCcchAndLteUtraContainerDecode() {
        // Synthetic DL-CCCH CellUpdateConfirm-CCCH (r3, cell-FACH).
        val cuc = L3Message(1, 1, 1, L3Layer.UMTS_RRC, false, "DL-CCCH", "Cell Update Confirm-CCCH", null, 12, 10687, bytes("000400004800000080"))
        val cucTree = decoder.decode(cuc)!!
        assertEquals("cell-FACH", cucTree.find("rrc-StateIndicator")!!.value)
        // Unknown numeric SIB tag falls back to extension SIB decoding (SIB19).
        val numericExt = L3Message(1, 1, 1, L3Layer.UMTS_RRC, false, "BCCH-BCH", "SysInfoType (70)", null, null, null, bytes("650001c0b4ce0c73e0b22b8631b05f45c318d86309b21088e424242400"))
        assertEquals("SysInfoType19", decoder.decode(numericExt)!!.name)
        // LTE RRCConnectionRelease carrying utra-BCCH-Container-r9 expands its System-Information-Container in place.
        val lteRel = L3Message(
            1, 1, 1, L3Layer.LTE_RRC, false, "DL-DCCH", "RRC Connection Release", null, 1, 1850,
            bytes("2a0ac40f7011000838848032570dc07a1b0b089388c8c08009f248d084f00488180841f8cd9c00d12a6c21e00941436586216d6804606004195fffff56110025501a07401fe07fff82421e0521815003000191be562bcc20fe000007eb794ce064048f1202cc810040110018088b958803584813640403004433000f10c02db63400861128164610bd000180a00000"),
            "DL-DCCH-Message",
        )
        val container = decoder.decode(lteRel)!!.find("utra-BCCH-Container-r9")!!
        assertNull(container.value)
        fun part(name: String) = container.children.first { it.name == name }
        assertEquals("9320", part("sysInfoType1").find("cn-CommonGSM-MAP-NAS-SysInfo")!!.find("lac")!!.value)
        assertEquals("-18", part("sysInfoType3").find("q-QualMin")!!.value)
    }
}
