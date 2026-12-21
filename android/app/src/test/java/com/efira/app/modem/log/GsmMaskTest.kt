package com.efira.app.modem.log

import com.efira.app.modem.Rat
import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.GsmRrTree
import com.efira.app.modem.asn1.RlcMacTree
import com.efira.app.modem.log.RrcMaskTest.Companion.find
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** GsmMask: 2G RR and RLC/MAC messages with their identities replaced (GsmTreeTest decodes them unmasked). */
class GsmMaskTest {
    private val known = KnownIds()
    private val mask = IdMask(Random(3), known)

    private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun masked(hex: String, packet: Boolean, channel: String? = "CCCH", uplink: Boolean = false): Pair<AsnNode, AsnNode> {
        fun tree(b: ByteArray) = (if (packet) RlcMacTree.decode(b, uplink) else GsmRrTree.decode(b, channel, uplink))!!
        val message = bytes(hex)
        assertTrue(GsmMask.walk(Learning(message.copyOf(), known), packet, channel, uplink))
        val out = message.copyOf()
        assertTrue(GsmMask.walk(Masking(out, mask), packet, channel, uplink))
        val looking = Looking(out, known)
        assertTrue(GsmMask.walk(looking, packet, channel, uplink))
        assertNull(looking.found)
        return tree(message) to tree(out)
    }

    private fun leaves(node: AsnNode, path: String = ""): List<Pair<String, String?>> =
        if (node.children.isEmpty()) listOf("$path/${node.name}" to node.value) else node.children.flatMap { leaves(it, "$path/${node.name}") }

    /** Names of the fields that differ after masking. */
    private fun changed(trees: Pair<AsnNode, AsnNode>): Set<String> {
        // Trailing raw bytes ("rest") become filler after masking; skip them.
        val before = leaves(trees.first).filter { !it.first.endsWith("/rest") }
        val after = leaves(trees.second).filter { !it.first.endsWith("/rest") }
        assertEquals(before.map { it.first }, after.map { it.first })
        return before.zip(after).filter { (a, b) -> a != b }.map { it.first.first.substringAfterLast('/') }.toSet()
    }

    @Test
    fun theCellsBroadcast() {
        val si3 = masked("49061bccad62f2103727c8001e556544a400004e252b2b", packet = false, channel = "BCCH")
        assertEquals(setOf("cellIdentity", "locationAreaIdentification", "gprsRaColour") - if ("gprsRaColour" in changed(si3)) emptySet() else setOf("gprsRaColour"), changed(si3))
        assertEquals(mask.cell(Rat.GSM, 0xCCAD).toString(), si3.second.find("cellIdentity")!!.value)
        assertEquals("262-01 LAC ${mask.area(Rat.GSM, 0x3727)}", si3.second.find("locationAreaIdentification")!!.value)
        // Channel lists and options stay unchanged.
        assertEquals(emptySet<String>(), changed(masked("55061900000000000002000100000000000000a400002b", packet = false, channel = "BCCH")))
        assertEquals(setOf("rac"), changed(masked("dc8000b03eca94254a76a32deb2b2b2b2b2b2b2b2b2b", packet = true)))
    }

    @Test
    fun pagingAndAssignments() {
        val paging = masked("2d062200f5d97e6de1eae02d2b2b2b2b2b2b2b2b2b2b2b", packet = false)
        assertEquals(setOf("tmsi1", "tmsi2"), changed(paging))
        assertEquals("%08x".format(mask.temporary(0xF5D97E6D, 32)), paging.second.find("tmsi1")!!.value)
        // Immediate assignment: the training sequence is the cell's colour code, so it is masked too.
        assertEquals(setOf("trainingSequence"), changed(masked("2d063f100d204a7f914a010040b708a096748b2b2b2b2b2b", packet = false)) - "tlli")
        assertEquals(emptySet<String>(), changed(masked("7f", packet = false, channel = "RACH", uplink = true)))
        assertEquals(emptySet<String>(), changed(masked("0672", packet = false, channel = "RACH", uplink = true)))
        assertEquals(emptySet<String>(), changed(masked("7f", packet = true, uplink = true)))
    }

    @Test
    fun packetMessagesKeepTheirMeasure() {
        for (hex in listOf("242f152000000002c0b843d8020b2b2b2b2b2b2b2b2b", "08170022552095e8c4032b2b2b2b2b2b2b2b2b2b2b2b", "1c7b0aaa61cdcc3df41e41280b012e872b2b2b2b2b2b", "283d82080e6482523d2c04b82b2b2b2b2b2b2b2b2b2b")) {
            val allowed = setOf("tlli", "contentionResolutionTlli", "trainingSequence")
            assertEquals(hex, emptySet<String>(), changed(masked(hex, packet = true)) - allowed)
        }
        assertEquals(emptySet<String>(), changed(masked("140c0200172a06f7bd8b2b2b2b2b2b2b2b2b2b2b2b2b00", packet = true, uplink = true)))
        // A control acknowledgement, identified by the UE's TLLI.
        val ack = RrcMaskTest.Companion.Bits().number(1, 6).number(0xC1234567, 32).number(3, 2).bytes().joinToString("") { "%02x".format(it) }
        val trees = masked(ack, packet = true, uplink = true)
        assertEquals(setOf("tlli"), changed(trees))
        assertEquals("%08x".format(mask.temporary(0xC1234567, 32)), trees.second.find("tlli")!!.value)
    }

    @Test
    fun aNeighboursBsicIsTheOneOfTheReadings() {
        // Handover command: NCC 3, BCC 5, ARFCN 700.
        val handover = masked("062b 9dbc 08 41 23 11 0a", packet = false, channel = "FACCH")
        val code = mask.code(Rat.GSM, 3 * 8 + 5)
        assertEquals(listOf((code shr 3).toString(), (code and 7).toString(), "700"), listOf("ncc", "bcc", "bcchArfcn").map { handover.second.find(it)!!.value })
        // Measurement report with one neighbour of BSIC 35.
        val bits = RrcMaskTest.Companion.Bits().number(0x0615, 16).raw("0 0").number(40, 6).raw("0 0").number(41, 6).raw("0").number(1, 3).number(2, 3).number(1, 3).number(30, 6).number(4, 5).number(29, 6)
        val hex = bits.bytes().copyOf(18).joinToString("") { "%02x".format(it) }
        val report = masked(hex, packet = false, channel = "SACCH", uplink = true)
        assertEquals("${code shr 3}${code and 7}", report.second.find("bsic")!!.value)
        assertEquals(report.first.find("rxlev")!!.value, report.second.find("rxlev")!!.value)
        assertNotEquals("35", report.second.find("bsic")!!.value)
    }
}
