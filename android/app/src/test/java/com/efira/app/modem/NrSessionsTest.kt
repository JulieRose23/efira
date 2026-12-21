package com.efira.app.modem

import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmRaw
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 5G registration and PDU sessions from NAS logged by a Pixel 9 (Shannon) on Vodafone.de SA. */
class NrSessionsTest {
    /** What the Shannon decoder keeps between readings and packets: each test its own. */
    private val sdm = SdmState()

    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private var number = 0L

    private fun nas(payload: String): L3Message =
        SdmDecode.log(QcLogRaw(++number, 1_000L + number, 1, SdmRaw.signalCode(0x01, 0x09), hex(payload)), sdm) as L3Message

    private val registrationRequest = "01350000417e004129000bf262f220c3881ae6d8f1cc100207402e04f070f0f02f0201015262f22000c0f91707f0f0c040198030180100530101"
    private val registrationAccept = "00380000427e0042010177000bf262f220c3881ae6d8f1d154070062f22000c0f915020101210111500200005e010516012c3408030111f0030411f2a3"
    private val imsAccept = "00760001c22e060ac212000905000631200101ff050604000604000659332909028e505ae6080bc5cd22010175000b60000852010105040268687900090520420101050701607b002c800001102a0108f004000523000000000000001f0001102a0108f004000952000000000000001c00100205dc250403696d73"
    private val webAccept = "00960001c22e0509c213000909000631200101ff09060c00010c0001290d03331d54b434926bd5645e54f322010175000f50000c520101090406fefecaca0f0f7900090920420101090701507b003a80000d048b071e7d000d048b071e7e0003102a0108600000030000000000000000530003102a01086000000300000000000000015300100205dc25100377656208766f6461666f6e65026465"
    /** The DL NAS Transport carrying the IMS accept, logged separately before it. */
    private val imsTransport = "007e0000687e00680100762e060ac212000905000631200101ff050604000604000659332909028e505ae6080bc5cd22010175000b60000852010105040268687900090520420101050701607b002c800001102a0108f004000523000000000000001f0001102a0108f004000952000000000000001c00100205dc250403696d731206"
    private val webReleased = "00050001d32e0507d324"

    @Test
    fun registrationAndSessions() {
        val tracker = SessionTracker()
        for (payload in listOf(registrationRequest, registrationAccept, imsTransport, imsAccept, webAccept)) tracker.on(nas(payload))
        val sessions = tracker.of(0)!!
        val guti = sessions.nrGuti!!
        assertEquals("262", guti.mcc)
        assertEquals("02", guti.mnc)
        assertEquals("C3 220 1A", guti.amf)
        assertEquals("E6D8F1D1", guti.tmsiHex)

        assertEquals(listOf(5, 6), sessions.pduSessions.map { it.identity })
        val web = sessions.pduSessions[0]
        assertEquals("web.vodafone.de", web.dnn)
        assertEquals(9, web.fiveQi)
        assertEquals("4000 Mbps", web.ambrDown)
        assertEquals("4000 Mbps", web.ambrUp)
        assertEquals("331d:54b4:3492:6bd5", web.ipv6)
        assertEquals("100.94.84.243", web.ipv4)
        assertEquals(1, web.sst)
        assertNull(web.sd)
        val ims = sessions.pduSessions[1]
        assertEquals("ims", ims.dnn)
        assertEquals(5, ims.fiveQi)
        assertEquals("384 Kbps", ims.ambrDown)
        assertEquals("8e50:5ae6:80b:c5cd", ims.ipv6)
        assertNull(ims.ipv4)
        // P-CSCFs come in the IMS session's extended PCO; the web session has none.
        assertEquals(listOf("2a01:8f0:400:523::1f", "2a01:8f0:400:952::1c"), ims.pcscf)
        assertTrue(web.pcscf.isEmpty())
        // Per-flow QoS descriptions from IE 0x79 (QFI, 5QI, default flag); the mapped EPS bearer is skipped.
        assertEquals(listOf(NrQosFlow(qfi = 9, fiveQi = 9, default = true)), web.qosFlows)
        assertEquals(listOf(NrQosFlow(qfi = 5, fiveQi = 5, default = true)), ims.qosFlows)
        // A network-initiated release removes one session; the other stays.
        tracker.on(nas(webReleased))
        assertEquals(listOf(6), tracker.of(0)!!.pduSessions.map { it.identity })
        // A new initial registration clears the sessions; the GUTI stays until a new one arrives.
        tracker.on(nas(registrationRequest))
        assertTrue(tracker.of(0)!!.pduSessions.isEmpty())
        assertEquals("E6D8F1D1", tracker.of(0)!!.nrGuti!!.tmsiHex)
    }

    @Test
    fun aSessionSetUpBeforeListeningComesFromItsModification() {
        val tracker = SessionTracker()
        // PDU Session Modification Command for session 7, never seen set up: Session-AMBR 10 / 20 Mbit/s.
        val command = L3Message(1, 0, 1, com.efira.app.modem.qc.L3Layer.NR_SM, false, null, "5GSM", null, null, null, hex("2e0700cb2a0606000a060014"))
        assertTrue(tracker.on(command))
        val session = tracker.of(0)!!.pduSessions.single()
        assertEquals(7, session.identity)
        assertNull(session.dnn)
        assertNull(session.fiveQi)
        assertEquals("10 Mbps", session.ambrDown)
        assertEquals("20 Mbps", session.ambrUp)
    }

    @Test
    fun ambrUnits() {
        assertEquals("384 Kbps", Nas5g.rate(4, 6))
        assertEquals("1 Mbps", Nas5g.rate(1, 1000))
        assertEquals("1.024 Mbps", Nas5g.rate(5, 4))
        assertEquals("4000 Mbps", Nas5g.rate(12, 1))
        assertEquals("4.295 Tbps", Nas5g.rate(10, 16777))
        assertEquals("10 Mbps", Nas5g.rate(6, 10))
        assertNull(Nas5g.rate(0, 5))
    }

    @Test
    fun ipv6WrittenShort() {
        fun address(text: String) = hex(text)
        assertEquals("2a01:8f0:400:523::1f", Pco.ipv6(address("2a0108f004000523000000000000001f")))
        // The longest zero run is compressed; a single zero group is not.
        assertEquals("2001:db8:0:1::1", Pco.ipv6(address("20010db8000000010000000000000001")))
        assertEquals("::1", Pco.ipv6(address("00000000000000000000000000000001")))
        assertEquals("1:2:3:4:5:6:7:8", Pco.ipv6(address("00010002000300040005000600070008")))
        // An IPv4 P-CSCF among other containers.
        assertEquals(listOf("10.1.2.3"), Pco.pcscf(address("80000d0408080808000c040a010203")))
    }

    @Test
    fun qosFlowModificationCreatesModifiesAndDeletesFlows() {
        val tracker = SessionTracker()
        tracker.on(nas(imsAccept))
        // 0xCB Modification Command for session 6: IE 0x79 creates QFI 1 (5QI 1, GFBR UL 64 Kbps [unit 1, 64], GFBR DL 64 Kbps, MFBR UL 128 Kbps, MFBR DL 128 Kbps).
        val createVoice = L3Message(
            1, 0, 1, com.efira.app.modem.qc.L3Layer.NR_SM, false, null, "5GSM", null, null, null,
            hex("2e0600cb79001a0120450101010203010040030301004004030100800503010080"),
        )
        assertTrue(tracker.on(createVoice))
        val flows = tracker.of(0)!!.pduSessions.single().qosFlows
        assertEquals(2, flows.size)
        assertEquals(NrQosFlow(qfi = 1, fiveQi = 1, gfbrDown = "64 Kbps", gfbrUp = "64 Kbps", mfbrDown = "128 Kbps", mfbrUp = "128 Kbps", default = false), flows[0])
        assertEquals(5, flows[1].qfi)

        // Modify QFI 1 MFBR DL to 256 Kbps (op=3 -> 0x60), keeping existing 5QI and GFBR.
        val modifyVoice = L3Message(
            2, 0, 1, com.efira.app.modem.qc.L3Layer.NR_SM, false, null, "5GSM", null, null, null,
            hex("2e0600cb7900080160410503010100"),
        )
        assertTrue(tracker.on(modifyVoice))
        assertEquals("256 Kbps", tracker.of(0)!!.pduSessions.single().qosFlows[0].mfbrDown)
        assertEquals(1, tracker.of(0)!!.pduSessions.single().qosFlows[0].fiveQi)

        // Delete QFI 1 (op=2 -> 0x40, 0 params).
        val deleteVoice = L3Message(
            3, 0, 1, com.efira.app.modem.qc.L3Layer.NR_SM, false, null, "5GSM", null, null, null,
            hex("2e0600cb790003014000"),
        )
        assertTrue(tracker.on(deleteVoice))
        assertEquals(listOf(5), tracker.of(0)!!.pduSessions.single().qosFlows.map { it.qfi })
    }

    @Test
    fun aFlowDescriptionWithAMappedEpsBearerKeepsTheParametersAfterIt() {
        val tracker = SessionTracker()
        tracker.on(nas(imsAccept))
        // Creates QFI 2: 5QI 2, mapped EPS bearer 5 (parameter 0x07), GFBR UL 64 Kbps.
        val create = L3Message(
            1, 0, 1, com.efira.app.modem.qc.L3Layer.NR_SM, false, null, "5GSM", null, null, null,
            hex("2e0600cb79000e0220430101020701500203010040"),
        )
        assertTrue(tracker.on(create))
        assertEquals(NrQosFlow(qfi = 2, fiveQi = 2, gfbrUp = "64 Kbps"), tracker.of(0)!!.pduSessions.single().qosFlows[0])
    }

    @Test
    fun deletingTheLastFlowLeavesNone() {
        val tracker = SessionTracker()
        tracker.on(nas(imsAccept))
        assertEquals(listOf(5), tracker.of(0)!!.pduSessions.single().qosFlows.map { it.qfi })
        // Deletes QFI 5 (operation 2, no parameters): the session stays, without flows.
        val delete = L3Message(
            1, 0, 1, com.efira.app.modem.qc.L3Layer.NR_SM, false, null, "5GSM", null, null, null,
            hex("2e0600cb790003054000"),
        )
        assertTrue(tracker.on(delete))
        val session = tracker.of(0)!!.pduSessions.single()
        assertTrue(session.qosFlows.isEmpty())
        assertEquals(5, session.fiveQi)
    }

    @Test
    fun aSessionFirstSeenWithOnlyAGbrFlowHasNo5qi() {
        val tracker = SessionTracker()
        // Session 6, set up before listening: the command adds only QFI 1 (5QI 1, not the default flow), as in the test above.
        val createVoice = L3Message(
            1, 0, 1, com.efira.app.modem.qc.L3Layer.NR_SM, false, null, "5GSM", null, null, null,
            hex("2e0600cb79001a0120450101010203010040030301004004030100800503010080"),
        )
        assertTrue(tracker.on(createVoice))
        val session = tracker.of(0)!!.pduSessions.single()
        assertEquals(6, session.identity)
        assertNull(session.fiveQi)
        assertEquals(listOf(1), session.qosFlows.map { it.qfi })
        // Deletes QFI 1: the session's 5QI stays unknown.
        val deleteVoice = L3Message(
            2, 0, 1, com.efira.app.modem.qc.L3Layer.NR_SM, false, null, "5GSM", null, null, null,
            hex("2e0600cb790003014000"),
        )
        assertTrue(tracker.on(deleteVoice))
        val after = tracker.of(0)!!.pduSessions.single()
        assertNull(after.fiveQi)
        assertTrue(after.qosFlows.isEmpty())
    }
}
