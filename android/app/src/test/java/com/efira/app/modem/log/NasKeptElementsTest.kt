package com.efira.app.modem.log

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.NasGsm
import com.efira.app.modem.asn1.NasLte
import com.efira.app.modem.asn1.NasNr
import com.efira.app.modem.asn1.NasTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every element the anonymous copy keeps whole, by protocol, message type and identifier, against the reviewed list
 * in `modem/nas/kept-elements.txt`. An IEI means different things in different messages, so a kept name given to an
 * identifier of another message (a shared table, a guessed one for an undescribed type) shows up here as a new line.
 *
 * Each message type of each protocol is decoded with every optional identifier in turn (a TLV of one octet, a half
 * octet with value 1), and the name the decoder gives that element is noted if it is on [NasMask.KEPT].
 */
class NasKeptElementsTest {
    private class Record(val name: String, val at: Int)

    private class Trace : NasTrace {
        val records = ArrayList<Record>()
        override fun element(name: String, at: Int, size: Int) {
            records += Record(name, at)
        }

        override fun half(name: String, at: Int, upper: Boolean) {
            // The upper nibble of a mandatory pair that is spare has no name.
            if (upper && name.isEmpty()) return
            records += Record(name, at)
        }

        override fun end(at: Int) = Unit
        override fun done() = Unit
    }

    private val found = sortedSetOf<String>()
    private val failures = ArrayList<String>()

    private fun unknown(name: String) = name.isEmpty() || name.startsWith("element 0x")

    /**
     * [head] up to and including the message type [type]. [tail]: the protocol and type under which elements of a
     * nested attach (an ESM message followed by the rest of its attach) are listed.
     */
    private fun probe(protocol: String, head: ByteArray, type: Int, decode: (ByteArray, NasTrace) -> AsnNode?, tail: Map<String, String> = emptyMap()) {
        val key = "%02X".format(type)
        // Room after an identifier for a TLV-E value of 0x0100 octets.
        val zero = head.copyOf(head.size + PADDING)
        val bare = Trace()
        try {
            decode(zero, bare)
        } catch (e: Exception) {
            failures += "$protocol $key: $e"
            return
        }
        val first = bare.records.indexOfFirst { unknown(it.name) }
        val mandatory = if (first < 0) bare.records.size else first
        for (record in bare.records.take(mandatory)) note(protocol, key, "M", record.name)
        if (first < 0) return
        // A zero octet read as an optional element: identifier 0, length 0, value two octets on.
        val at = bare.records[first].at - 2
        for (iei in 1..0xFF) {
            if (iei >= 0x80 && iei and 0x0F != 1) continue
            val message = zero.copyOf(at + PADDING)
            message[at] = iei.toByte()
            message[at + 1] = 1
            val trace = Trace()
            val tree = try {
                decode(message, trace)
            } catch (e: Exception) {
                failures += "$protocol $key %02X: $e".format(iei)
                continue
            }
            val record = trace.records.getOrNull(mandatory) ?: continue
            if (record.at < at || record.at > at + 3 || unknown(record.name)) continue
            val id = if (iei >= 0x80) "%X-".format(iei shr 4) else "%02X".format(iei)
            val nested = tree?.children?.firstOrNull { it.name in tail }?.name
            if (nested != null) {
                val (p, t) = tail.getValue(nested).split(' ')
                note(p, t, id, record.name)
            } else {
                note(protocol, key, id, record.name)
            }
        }
    }

    private fun note(protocol: String, type: String, id: String, name: String) {
        if (name in NasMask.KEPT) found += "$protocol $type $id $name"
    }

    private fun probeAll() {
        for (type in 0..0xFF) {
            probe("NR_SM", byteArrayOf(0x2E, 1, 1, type.toByte()), type, { m, t -> NasNr.decode(m, t) })
            probe("NR_MM", byteArrayOf(0x7E, 0, type.toByte()), type, { m, t -> NasNr.decode(m, t) })
            for (uplink in listOf(true, false)) {
                probe("LTE_EMM", byteArrayOf(0x07, type.toByte()), type, { m, t -> NasLte.decode(m, uplink, t) })
                probe("LTE_ESM", byteArrayOf(0x02, 1, type.toByte()), type, { m, t -> NasLte.decode(m, uplink, t) }, ATTACH_TAILS)
            }
        }
        // 2G and 3G: the protocol discriminator in the low nibble. MM, CC and SS number the phone's messages in the
        // top two bits of the type, which the decoder drops, so only 0x00–0x3F are distinct there.
        for ((pd, protocol) in GSM_PROTOCOLS) {
            val types = if (protocol in SEQUENCED) 0..0x3F else 0..0xFF
            for (type in types) for (uplink in listOf(true, false)) {
                probe(protocol, byteArrayOf(pd.toByte(), type.toByte()), type, { m, t -> NasGsm.decode(m, uplink, t) })
            }
        }
    }

    private fun reviewed(): List<String> = javaClass.getResourceAsStream("/modem/nas/kept-elements.txt")!!.bufferedReader().readLines()
        .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { it.split(Regex("\\s+")).joinToString(" ") }

    @Test
    fun everyKeptElementIsOneThatWasReviewed() {
        probeAll()
        assertEquals("decoding threw", emptyList<String>(), failures)
        val reviewed = reviewed()
        assertEquals("duplicate lines in the list", reviewed.size, reviewed.toSet().size)
        val expected = reviewed.toSortedSet()
        if (found != expected) {
            // The whole list as now decoded, to compare with the reviewed one line by line.
            File("build/kept-elements.found.txt").apply { parentFile?.mkdirs() }.writeText(found.joinToString("\n", postfix = "\n"))
        }
        val added = found - expected
        val gone = expected - found
        assertTrue(
            "kept elements not on the reviewed list (check each carries no identity, address, location or DNN):\n" +
                added.joinToString("\n") + "\nlisted but no longer kept:\n" + gone.joinToString("\n"),
            added.isEmpty() && gone.isEmpty(),
        )
    }

    @Test
    fun everyKeptNameHasAReviewedElement() {
        val names = reviewed().map { it.substringAfterLast(' ') }.toSet()
        // The RP cause is read inside an SMS's CP-DATA, which the probe does not build.
        assertEquals(setOf("rpCause"), NasMask.KEPT - names)
    }

    private companion object {
        const val PADDING = 300
        val GSM_PROTOCOLS = mapOf(3 to "GSM_CC", 5 to "GSM_MM", 8 to "GMM", 9 to "SMS", 10 to "GSM_SM", 11 to "SS")
        val SEQUENCED = setOf("GSM_MM", "GSM_CC", "SS")

        /** The rest of an attach after its ESM message, listed under the attach's own message type. */
        val ATTACH_TAILS = mapOf("attachAcceptRest" to "LTE_EMM 42", "attachRequestRest" to "LTE_EMM 41")
    }
}
