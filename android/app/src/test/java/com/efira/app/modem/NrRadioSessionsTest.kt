package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.asn1.Nas
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.ShellLinks
import com.efira.app.R
import com.efira.app.ui.modem.SaSessionItem
import com.efira.app.ui.modem.saSessionItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** PDU sessions from RRC, on a modem that logs no 5G NAS (Snapdragon 8 Gen 3, SA n78). */
class NrRadioSessionsTest {
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun leaf(name: String, value: Any?) = AsnNode(name, value?.toString(), emptyList())
    private fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
    private fun list(name: String, values: List<Int>) = AsnNode(name, null, values.mapIndexed { index, value -> leaf("[$index]", value) })

    private var number = 0L
    private var later = 0L
    private fun rrc(name: String, pdu: ByteArray = ByteArray(0), layer: L3Layer = L3Layer.NR_RRC, log: Int = 0) =
        L3Message(++number, 1_000L + number + later, 1, layer, false, null, name, null, null, null, pdu, asnType = if (layer == L3Layer.NR_RRC) "DL-DCCH-Message" else null, log = log)

    /** A tracker whose messages decode to the trees given with them. */
    private val trees = HashMap<L3Message, AsnNode>()
    private val tracker = SessionTracker { trees[it] }
    private fun on(name: String, tree: AsnNode) = tracker.on(rrc(name).also { trees[it] = tree })
    private fun radio() = tracker.of(0)?.radioSessions.orEmpty().associate { session -> session.identity to session.bearers.associate { it.drb to it.qfis } }

    private fun drb(id: Int, session: Int? = null, add: List<Int> = emptyList(), release: List<Int> = emptyList()) = node(
        "[0]",
        *listOfNotNull(
            session?.let {
                node("cnAssociation", node("sdap-Config", leaf("pdu-Session", it), list("mappedQoS-FlowsToAdd", add), list("mappedQoS-FlowsToRelease", release)))
            },
            leaf("drb-Identity", id),
        ).toTypedArray(),
    )

    private fun reconfiguration(add: List<AsnNode> = emptyList(), release: List<Int> = emptyList(), full: Boolean = false, more: List<AsnNode> = emptyList()): AsnNode {
        val bearers = node("radioBearerConfig", AsnNode("drb-ToAddModList", null, add), list("drb-ToReleaseList", release))
        val extension = AsnNode("nonCriticalExtension", null, listOfNotNull(leaf("fullConfig", "true").takeIf { full }) + more)
        return node("message", node("c1", node("rrcReconfiguration", node("criticalExtensions", node("rrcReconfiguration", bearers, extension)))))
    }

    private val first =
        "008a81463026807000817af031402e800561221ef5f90020fbd8016280458c6f20c41f0a70000809d7e02a47b33de03020660c83" +
        "7624b7ee65915ef58148e5c340de4f000da67fad4b73551b8a2185264d9b6483760fabb4fc666d88986d266a2c16b92fbd4112cc" +
        "0c4700d0910f0cc831faf23201d7b9152d0dc441cfb654cbf08bfccadfd9f249ea3c54fa142a6dedcb8a19b916db5a9f9d9f0ce9" +
        "7f632ebe4f0ab0a32f800127b5176b078e10236b0eb47048712c95b5840f11de137c492d68e1fd584780"

    private val second =
        "0488804d0160010af5f86280350002c708cb18df41883e16e00010158fc05f3ffe1820ae5eca9abc11bcbe115a9d9aa6d7fe82da" +
        "c63df15a7657d70413c7991c001c771f6e4fc7c651e286c04f6c81eb454df58a756c4369c3dc0563837787bbcb67b902ac8fd5b0" +
        "143589fe79fa670d390ca1963396712cf36217debbe168d6db392ca97d4ae4f3faf59037520d04acc73e6a44fe49fffc8e3a2901" +
        "92441bc38aef643adbbfa03d0aef5ac0596edd542a31cc3d21006affb8479eed6b161f8fe0e61f67ca1768e000"

    @Test
    fun sessionsOfARealRegistration() {
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val tracker = SessionTracker(decoder::decode)
        assertTrue(tracker.on(rrc("RRC Reconfiguration", hex(first))))
        assertTrue(tracker.on(rrc("RRC Reconfiguration", hex(second))))
        assertEquals(
            listOf(NrRadioSession(1, listOf(NrRadioBearer(1, listOf(1)))), NrRadioSession(2, listOf(NrRadioBearer(2, listOf(1))))),
            tracker.of(0)!!.radioSessions,
        )
        // The same configuration again changes nothing.
        assertFalse(tracker.on(rrc("RRC Reconfiguration", hex(second))))
    }

    @Test
    fun bearersComeAndGoWhileSessionsStay() {
        on("RRC Reconfiguration", reconfiguration(listOf(drb(1, 1, listOf(5)), drb(2, 2, listOf(9)))))
        assertEquals(mapOf(1 to mapOf(1 to listOf(5)), 2 to mapOf(2 to listOf(9))), radio())
        // A voice bearer of session 1, released again; PDCP alone changing leaves the flows.
        on("RRC Reconfiguration", reconfiguration(listOf(drb(3, 1, listOf(1)), drb(2))))
        assertEquals(mapOf(1 to mapOf(1 to listOf(5), 3 to listOf(1)), 2 to mapOf(2 to listOf(9))), radio())
        on("RRC Reconfiguration", reconfiguration(release = listOf(3)))
        assertEquals(mapOf(1 to listOf(5)), radio()[1])
        // Idle: no bearers, both sessions still there. The next connection may give a bearer identity to another session.
        assertTrue(on("RRC Release", node("message")))
        assertEquals(mapOf(1 to emptyMap<Int, List<Int>>(), 2 to emptyMap()), radio())
        on("RRC Setup", node("message"))
        on("RRC Reconfiguration", reconfiguration(listOf(drb(2, 1, listOf(5)))))
        assertEquals(mapOf(1 to mapOf(2 to listOf(5)), 2 to emptyMap()), radio())
        // RRC_INACTIVE only suspends them.
        assertFalse(on("RRC Release", node("message", node("suspendConfig"))))
    }

    @Test
    fun flowsMoveBetweenBearers() {
        on("RRC Reconfiguration", reconfiguration(listOf(drb(1, 1, listOf(5, 1)))))
        on("RRC Reconfiguration", reconfiguration(listOf(drb(2, 1, listOf(1)))))
        assertEquals(mapOf(1 to listOf(5), 2 to listOf(1)), radio()[1])
        on("RRC Reconfiguration", reconfiguration(listOf(drb(1, 1, listOf(7), release = listOf(5)))))
        assertEquals(mapOf(1 to listOf(7), 2 to listOf(1)), radio()[1])
    }

    @Test
    fun fullConfigurationDropsWhatItDoesNotSetUp() {
        on("RRC Reconfiguration", reconfiguration(listOf(drb(1, 1, listOf(5)), drb(2, 2, listOf(9)))))
        on("RRC Reconfiguration", reconfiguration(listOf(drb(2, 2, listOf(9))), full = true))
        assertEquals(mapOf(1 to emptyMap(), 2 to mapOf(2 to listOf(9))), radio())
        // A conditional handover's stored reconfiguration is not applied when it comes.
        val stored = node("conditionalReconfiguration", reconfiguration(listOf(drb(4, 4, listOf(4))), full = true))
        assertFalse(on("RRC Reconfiguration", reconfiguration(more = listOf(stored))))
        // Bearers under the second key (NR-DC) count too.
        val dual = node("radioBearerConfig2", AsnNode("drb-ToAddModList", null, listOf(drb(5, 2, listOf(3)))))
        on("RRC Reconfiguration", reconfiguration(more = listOf(dual)))
        assertEquals(mapOf(2 to listOf(9), 5 to listOf(3)), radio()[2])
    }

    private val registrationRequest = "7e004129000bf262f220c3881ae6d8f1cc100207402e04f070f0f02f0201015262f22000c0f91707f0f0c040198030180100530101"

    private fun carrying(nas: AsnNode) = node("message", AsnNode("dedicatedNAS-Message", null, nas.children))

    @Test
    fun gutiFromWhatThePhoneSends() {
        on("RRC Reconfiguration", reconfiguration(listOf(drb(1, 1, listOf(5)))))
        // An initial registration, readable inside RRC Setup Complete, ends the sessions.
        assertTrue(on("RRC Setup Complete", carrying(Nas.nr(hex(registrationRequest))!!)))
        assertTrue(radio().isEmpty())
        assertEquals("E6D8F1CC", tracker.of(0)!!.sentGuti!!.tmsiHex)
        assertEquals("C3 220 1A", tracker.of(0)!!.sentGuti!!.amf)
        assertNull(tracker.of(0)!!.nrGuti)
        fun service(set: Int, tmsi: String) = node(
            "message", node("dedicatedNAS-Message", leaf("messageType", "0x4c"), node("sTmsi", leaf("type", "5G-S-TMSI"), leaf("amfSetId", set), leaf("amfPointer", 0x1A), leaf("tmsi", tmsi))),
        )
        // A Service Request names the phone by the current TMSI; the region comes from the GUTI of the same AMF.
        on("RRC Setup Complete", service(0x220, "0a0b0c0d"))
        assertEquals("C3 220 1A 0A0B0C0D", tracker.of(0)!!.sentGuti!!.let { "${it.amf} ${it.tmsiHex}" })
        on("RRC Setup Complete", service(0x221, "0a0b0c0d"))
        assertNull(tracker.of(0)!!.sentGuti)
    }

    @Test
    fun silentOnlyWithoutNasLogs() {
        fun nas(name: String) = tracker.on(rrc(name, log = L3.NR_RRC).also { trees[it] = carrying(node("nas", leaf("ciphered", "00"))) })
        // Other vendors' modems leave some NAS out of their logs: that says nothing.
        repeat(6) { assertFalse(on("DL Information Transfer", carrying(node("nas", leaf("ciphered", "00"))))) }
        later = 60_000
        assertFalse(on("RRC Reconfiguration", reconfiguration()))
        // Qualcomm's logs may come seconds later, in one batch.
        repeat(6) { assertFalse(nas("DL Information Transfer")) }
        later += 11_000
        assertFalse(nas("UL Information Transfer"))
        // No registration needed, and any RRC message tells the time.
        later += 1_000
        assertTrue(tracker.on(rrc("Measurement Report", log = L3.NR_RRC)))
        assertTrue(tracker.of(0)!!.nasSilent)
        assertEquals(listOf(R.string.modem_sessions_nas_silent), saSessionItems(tracker.of(0)).map { (it as SaSessionItem.Note).text })
        // One 5G NAS log from any SIM: the modem does log it.
        assertTrue(tracker.on(rrc("Registration Complete", hex("7e0043"), L3Layer.NR_MM)))
        assertFalse(tracker.of(0)!!.nasSilent)
        assertEquals(listOf(R.string.modem_sessions_none), saSessionItems(tracker.of(0)).map { (it as SaSessionItem.Note).text })
    }

    @Test
    fun androidConnectionsStandInForTheSessions() {
        val given = listOf(
            DataLink(101, "CONNECTED", null, null, listOf("default"), iface = "rmnet_data0", ipv6 = "2001:db8::1"),
            DataLink(102, "CONNECTED", null, null, listOf("ims"), iface = "rmnet_data6", ipv6 = "2001:db8::2", pcscf = listOf("2001:db8::53")),
        )
        val registry = listOf(DataLink(-1, "CONNECTED", "internet.example", "Internet", listOf("default", "supl"), "NR", "rmnet_data0", mtu = 1500, qci = "9", nrQos = true))
        val named = given.namedBy(registry)
        assertEquals(listOf("internet.example", null), named.map { it.apn })
        assertEquals("9", named[0].qci)
        assertEquals(listOf("default"), named[0].types)
        assertEquals("2001:db8::1", named[0].ipv6)
        assertEquals(given[1], named[1])

        tracker.on(ShellLinks(1, 1, 1, named))
        on("RRC Reconfiguration", reconfiguration(listOf(drb(1, 1, listOf(5)))))
        assertEquals(listOf("link-rmnet_data0", "link-rmnet_data6", "radio-1:1", "note-${R.string.modem_sessions_partial}"), saSessionItems(tracker.of(0)).map { it.id })
        // Leaving for idle keeps the list's shape.
        on("RRC Release", node("message"))
        assertEquals("radio-1:1", saSessionItems(tracker.of(0))[2].id)
    }
}
