package com.efira.app.modem.qc

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.asn1.MessageSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** A NAS message a modem logs twice, under its security header and plain: one row. Hand-built messages. */
class NasTwinTest {
    private var number = 0L

    private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** Qualcomm's NAS log: version 1, release 9.5.0, then the message. */
    private fun qc(at: Long, code: Int, hex: String, sim: Int = 1) = QcLogRaw(++number, at, sim, code, bytes("01 09 05 00 $hex"))

    /** Shannon's LTE EMM item: direction (1 up, 2 down), length, a byte, then the message. */
    private fun shannon(at: Long, up: Boolean, hex: String): QcLogRaw {
        val message = bytes(hex)
        return QcLogRaw(++number, at, 1, 0x625A, byteArrayOf(if (up) 1 else 2, message.size.toByte(), 0, 0) + message)
    }

    /** Qualcomm's 5G NAS log: version 1, three bytes, release 15.4.0, then the message. */
    private fun qc5(at: Long, code: Int, hex: String) = QcLogRaw(++number, at, 1, code, bytes("01 00 00 00 0f 04 00 $hex"))

    /** Shannon's NR NAS item: direction (1 up, else down), length, two bytes, then the message. */
    private fun shannonNr(at: Long, up: Boolean, hex: String): QcLogRaw {
        val message = bytes(hex)
        return QcLogRaw(++number, at, 1, 0x6109, byteArrayOf(if (up) 1 else 2, message.size.toByte(), 0, 0, 0) + message)
    }

    private fun rows(vararg raws: QcLogRaw): List<String> {
        val stream = L3Stream()
        return raws.mapNotNull { QcDecode.log(it, stream) as L3Message? }.map { (if (it.security != null) "protected " else "") + it.name }
    }

    private companion object {
        const val TAU = "07 48 01 0b f6 00 f1 10 00 01 01 23 45 67 89"
        const val IDENTITY = "07 55 01"
        const val INTEGRITY = "17 11 22 33 44 05"
        const val CIPHERED = "27 11 22 33 44 05"
        const val CONFIGURATION_UPDATE = "7e 00 54"
        const val REGISTRATION_COMPLETE = "7e 00 43"
        const val INTEGRITY_5G = "7e 01 11 22 33 44 05"
        const val CIPHERED_5G = "7e 02 11 22 33 44 05"
    }

    @Test
    fun theSecondCopyIsNoRow() {
        // Uplink the plain log comes first, downlink the protected one; either way one row, the first.
        assertEquals(listOf("Tracking Area Update Request"), rows(qc(1_000, L3.LTE_EMM_OUT, TAU), qc(1_002, L3.LTE_EMM_PROT_OUT, "$INTEGRITY $TAU")))
        assertEquals(listOf("protected Identity Request"), rows(qc(1_000, L3.LTE_EMM_PROT_IN, "$CIPHERED $IDENTITY"), qc(1_001, L3.LTE_EMM_IN, IDENTITY)))
        // A Shannon NAS item pair the same way.
        assertEquals(listOf("protected Identity Request"), rows(shannon(1_000, false, "$CIPHERED $IDENTITY"), shannon(1_001, false, IDENTITY)))
    }

    @Test
    fun aFiveGCopyIsNoRowEither() {
        // 0xB808 (protected, downlink) before 0xB80A; 0xB80B (plain, uplink) before 0xB809: one row each.
        assertEquals(
            listOf("protected Configuration Update Command"),
            rows(qc5(1_000, L3.NR_MM_PROT_IN, "$CIPHERED_5G $CONFIGURATION_UPDATE"), qc5(1_001, L3.NR_MM_IN, CONFIGURATION_UPDATE)),
        )
        assertEquals(
            listOf("Registration Complete"),
            rows(qc5(1_000, L3.NR_MM_OUT, REGISTRATION_COMPLETE), qc5(1_002, L3.NR_MM_PROT_OUT, "$INTEGRITY_5G $REGISTRATION_COMPLETE")),
        )
        // Shannon's NR NAS items the same way.
        assertEquals(
            listOf("protected Configuration Update Command"),
            rows(shannonNr(1_000, false, "$CIPHERED_5G $CONFIGURATION_UPDATE"), shannonNr(1_001, false, CONFIGURATION_UPDATE)),
        )
        assertEquals(
            listOf("Registration Complete"),
            rows(shannonNr(1_000, true, REGISTRATION_COMPLETE), shannonNr(1_002, true, "$INTEGRITY_5G $REGISTRATION_COMPLETE")),
        )
        // An LTE message and a 5G one with the same bytes are not twins.
        assertEquals(2, rows(qc5(1_000, L3.NR_MM_PROT_IN, "$CIPHERED_5G $CONFIGURATION_UPDATE"), qc(1_001, L3.LTE_EMM_IN, CONFIGURATION_UPDATE)).size)
    }

    @Test
    fun whatIsNoTwin() {
        // Two plain copies: a message sent again.
        assertEquals(listOf("Tracking Area Update Request", "Tracking Area Update Request"), rows(qc(1_000, L3.LTE_EMM_OUT, TAU), qc(1_019, L3.LTE_EMM_OUT, TAU)))
        // Too far apart, another SIM, another direction.
        assertEquals(2, rows(qc(1_000, L3.LTE_EMM_PROT_IN, "$CIPHERED $IDENTITY"), qc(2_500, L3.LTE_EMM_IN, IDENTITY)).size)
        assertEquals(2, rows(qc(1_000, L3.LTE_EMM_PROT_IN, "$CIPHERED $IDENTITY"), qc(1_001, L3.LTE_EMM_IN, IDENTITY, sim = 2)).size)
        assertEquals(2, rows(qc(1_000, L3.LTE_EMM_PROT_IN, "$CIPHERED $IDENTITY"), qc(1_001, L3.LTE_EMM_OUT, IDENTITY)).size)
        // Each copy pairs once: plain, protected, plain again.
        assertEquals(
            listOf("Tracking Area Update Request", "Tracking Area Update Request"),
            rows(qc(1_000, L3.LTE_EMM_OUT, TAU), qc(1_002, L3.LTE_EMM_PROT_OUT, "$INTEGRITY $TAU"), qc(1_300, L3.LTE_EMM_OUT, TAU)),
        )
        // Ciphertext is no row at all.
        assertEquals(listOf("Identity Request"), rows(qc(1_000, L3.LTE_EMM_PROT_IN, "$CIPHERED 70 01 d5 d6 7c 89"), qc(1_001, L3.LTE_EMM_IN, IDENTITY)))
        assertNull(QcDecode.log(shannon(1_000, false, "$CIPHERED 70 01 d5 d6 7c 89")))
    }

    @Test
    fun theTreeShowsTheHeaderAboveTheMessage() {
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val message = QcDecode.log(qc(1_000, L3.LTE_EMM_PROT_IN, "$CIPHERED $IDENTITY")) as L3Message
        val tree = decoder.decode(message)!!
        assertEquals(
            listOf("protocolDiscriminator", "securityHeaderType", "messageAuthenticationCode", "sequenceNumber", "message"),
            tree.children.map { it.name },
        )
        assertEquals("integrity protected and ciphered", tree.children[1].value)
        assertEquals("0x55", tree.children.last().children.first { it.name == "messageType" }.value)
        // Its summary is the message's own: a Tracking Area Update Reject with its cause.
        val reject = QcDecode.log(qc(1_000, L3.LTE_EMM_PROT_IN, "$CIPHERED 07 4b 0a")) as L3Message
        val summary = MessageSummary.of(reject) { decoder.decode(it) }!!
        val plain = MessageSummary.of(QcDecode.log(qc(1_000, L3.LTE_EMM_IN, "07 4b 0a")) as L3Message) { decoder.decode(it) }!!
        assertEquals(plain.inside to plain.detail, summary.inside to summary.detail)
        assertEquals(true, summary.detail != null)
        // 5G: the 5GMM security header's fields, then the message.
        val nr = decoder.decode(QcDecode.log(qc5(1_000, L3.NR_MM_PROT_IN, "$CIPHERED_5G $CONFIGURATION_UPDATE")) as L3Message)!!
        assertEquals(
            listOf("extendedProtocolDiscriminator", "securityHeaderType", "messageAuthenticationCode", "sequenceNumber", "message"),
            nr.children.map { it.name },
        )
        assertEquals("integrity protected and ciphered", nr.children[1].value)
        fun AsnNode.flat(): String = "$name=$value" + children.joinToString(",", "[", "]") { it.flat() }
        val plainNr = decoder.decode(QcDecode.log(qc5(1_000, L3.NR_MM_IN, CONFIGURATION_UPDATE)) as L3Message)!!
        assertEquals(plainNr.children.map { it.flat() }, nr.children.last().children.map { it.flat() })
    }
}
