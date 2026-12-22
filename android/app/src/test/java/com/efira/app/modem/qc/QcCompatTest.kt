package com.efira.app.modem.qc

import com.efira.app.modem.CallState
import com.efira.app.modem.EventTracker
import com.efira.app.modem.LteCellId
import com.efira.app.modem.VolteCall
import com.efira.app.modem.payloadSize
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests covering newly added RACH, B0C2, protected NAS, the NR MIB log, DIAG events, and stats JSON privacy rules. */
class QcCompatTest {
    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun putU16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putU32(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 4) b[off + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
    }

    @Test
    fun nrRachAttemptV0TickOrderAndLegacyVersions() {
        val p = ByteArray(80)
        putU32(p, 0, 0L) // v0.0
        putU16(p, 8, 7) // counter
        p[17] = 0 // result success
        p[18] = 1 // contention-based
        p[19] = 0x0A // answered (bit 1) + resolved (bit 3)
        // v0.0 packs subframe in low 6 bits and frame in high 10 bits.
        putU16(p, 20, (512 shl 6) or 4)
        p[24] = 12 // prachConfig
        p[26] = 33 // root
        p[28] = 19 // preamble
        putU16(p, 32, 0x0041) // raRnti
        putU16(p, 44, (513 shl 6) or 2)
        putU16(p, 48, 0x1234) // temporaryRnti
        putU16(p, 50, 15) // TA

        val parsed = RachLogs.parse(1, 100, 1, RachLogs.NR_MAC_ATTEMPT, p) as NrRachTry
        assertEquals(7, parsed.counter)
        assertEquals(RadioTick(512, 4), parsed.sentAt)
        assertEquals(RadioTick(513, 2), parsed.answeredAt)
        assertTrue(parsed.answered)
        assertTrue(parsed.resolved)
        assertEquals(19, parsed.preamble)
        assertEquals(15, parsed.timingAdvance)

        // v1.0 layout (76 bytes min? check msg2 offset 52 + 24 = 76+)
        val v1 = ByteArray(96)
        putU32(v1, 0, 0x00010000L) // v1.0
        putU16(v1, 16, 3)
        v1[18] = 5
        v1[21] = 0
        v1[22] = 0
        v1[23] = 0
        val parsedV1 = RachLogs.parse(2, 200, 1, RachLogs.NR_MAC_ATTEMPT, v1) as? NrRachTry
        assertNotNull(parsedV1)
        assertEquals(3, parsedV1?.counter)
    }

    @Test
    fun iphoneTraceServingCellInfoVersions1To3() {
        // v3 real sample, identity and TAC replaced
        val v3 = IphoneTrace.servingCellInfo(hex("033a01f5050000454c00004b4b21001000341203000000ff0002030000"))
        assertNotNull(v3)
        assertEquals(LteCellId(1525L, 314), v3!!.first)
        assertEquals(15.0, v3.second.bandwidthMhz!!, 0.001)

        // v2: 16-bit earfcn/ulEarfcn, MNC digits at 21, MNC at 22
        val v2 = ByteArray(24)
        v2[0] = 2
        putU16(v2, 1, 100) // PCI
        putU16(v2, 3, 1300) // EARFCN
        v2[7] = 100 // 20 MHz
        putU32(v2, 9, 0x123456L)
        putU16(v2, 13, 4321)
        putU16(v2, 19, 255)
        v2[21] = 2
        putU16(v2, 22, 1)
        val parsedV2 = IphoneTrace.servingCellInfo(v2)
        assertNotNull(parsedV2)
        assertEquals(LteCellId(1300L, 100), parsedV2!!.first)
        assertEquals(0x123456L, parsedV2.second.cellId)
        assertEquals(4321, parsedV2.second.tac)
        assertEquals("255", parsedV2.second.network?.mcc)
        assertEquals("01", parsedV2.second.network?.mnc)
        assertEquals(20.0, parsedV2.second.bandwidthMhz!!, 0.001)

        // v1: no digits byte, MNC >= 100 implies 3 digits
        val v1 = ByteArray(23)
        v1[0] = 1
        putU16(v1, 1, 42)
        putU16(v1, 3, 6300)
        v1[7] = 50 // 10 MHz
        putU32(v1, 9, 999L)
        putU16(v1, 13, 777)
        putU16(v1, 19, 310)
        putU16(v1, 21, 410)
        val parsedV1 = IphoneTrace.servingCellInfo(v1)
        assertNotNull(parsedV1)
        assertEquals(LteCellId(6300L, 42), parsedV1!!.first)
        assertEquals("310", parsedV1.second.network?.mcc)
        assertEquals("410", parsedV1.second.network?.mnc)
        assertEquals(10.0, parsedV1.second.bandwidthMhz!!, 0.001)
    }

    @Test
    fun protectedNasIsTheMessageInsideOrNothing() {
        // LTE EMM integrity-only (header 1) Attach Complete: named, its header beside it, the log header unchanged.
        val lteInt = hex("01 09 05 00 17 01 02 03 04 00 07 43 00 03 52 00 c2")
        val msgLteInt = L3.parse(1, 100, 1, L3.LTE_EMM_PROT_OUT, lteInt)!!
        assertEquals("Attach Complete", msgLteInt.name)
        assertEquals(hex("07 43 00 03 52 00 c2").toList(), msgLteInt.pdu.toList())
        assertEquals("LTE NAS EMM protected OTA outgoing msg", MessageHeaders.of(msgLteInt)!!.name)
        // Header 2 with a deciphered body, as some modems write a downlink message they never log plain.
        val msgLteDec = L3.parse(2, 100, 1, L3.LTE_EMM_PROT_IN, hex("01 09 05 00 27 01 02 03 04 00 07 55 01"))!!
        assertEquals("Identity Request", msgLteDec.name)
        assertEquals(false, msgLteDec.uplink)
        // Header 2 with ciphertext: nothing.
        assertNull(L3.parse(2, 100, 1, L3.LTE_EMM_PROT_IN, hex("01 09 05 00 27 01 02 03 04 00 07 41 00")))

        val nrInt = hex("01 00 00 00 0f 04 00 7e 01 01 02 03 04 00 7e 00 43")
        val msgNrInt = L3.parse(3, 100, 1, L3.NR_MM_PROT_OUT, nrInt)!!
        assertEquals("Registration Complete", msgNrInt.name)
        assertEquals("NR5G NAS MM5G Protected OTA Outgoing Msg", MessageHeaders.of(msgNrInt)!!.name)
        assertNull(L3.parse(4, 100, 1, L3.NR_MM_PROT_IN, hex("01 00 00 00 0f 04 00 7e 02 01 02 03 04 00 7e 00 41 00")))
    }

    @Test
    fun theNrMibLogIsNoMessage() {
        // 0xB822 repeats the MIB the modem also logs over the air (0xB821): one source.
        assertNull(L3.parse(1, 100, 1, 0xB822, hex("03000000a501a0090b00c400447a")))
    }

    @Test
    fun eventsOutsideTheListGiveNothing() {
        val tracker = EventTracker { null }
        // GSM handover (430, 431, 1854, 1855), 3G and IRAT, NR cell, handover, reselection, SCG and MCG failure, NSA
        // switch, EMM timer, SIB read failure, LTE handover failure: named from the signalling or not at all.
        val dropped = listOf(
            430, 431, 432, 433, 434, 447, 448, 530, 531, 532, 533, 567, 571, 897, 900, 1424, 1425, 1428, 1429, 1430, 1431,
            1432, 1433, 1518, 1608, 1613, 1615, 1616, 1617, 1618, 1619, 1632, 1756, 1807, 1808, 1854, 1855, 1865, 1878,
            1889, 1890, 1931, 2142, 2479, 2480, 2570, 2571, 3184, 3188, 3189, 3190, 3215, 3243, 3252, 3269, 3270, 3271,
            3272, 3273, 3274, 3275, 3279, 3297, 3308, 3315, 3324, 3325, 3326, 3369, 3370, 3378, 3379, 3385, 3389, 3432,
            3460, 3465, 3471, 3472,
        )
        for ((n, id) in dropped.withIndex()) assertEquals(emptyList<String>(), tracker.on(DiagEvent(n.toLong(), 1000L + n, 1, id, ByteArray(16) { 1 })).map { it.title })
    }

    /**
     * A line as an earlier helper wrote it, or a log recorded with one, keeps "l2", "qdj", "nr_rlm", "nr_ntn",
     * "nr_afc", "cm_call" and more NAS states: they are read past, and nothing of them is written back.
     */
    @Test
    fun diagStatsRoundTripAndPrivacyOmissions() {
        val raw = JSONObject(
            """
            {
              "ms": 1000,
              "carriers": [],
              "nr": [{ "cc": 0, "pcell": true, "pci": 101, "arfcn": 632000, "tb": 0, "mbps": 0.0, "rssi": -45.5, "rssi_rx": [-45.5, -52.25, null, null] }],
              "gprs": { "dl_ts": 4, "ul_ts": 2, "rx": -78, "ul_rlc_kbps": 40.0, "egprs_c": 42, "gmsk_bep": 19, "psk8_bep": 24 },
              "gsm": { "ci": 14.5, "dsc": 33, "bcch_arfcn": 61, "bsic": 35, "cid": 4660, "lac": 22136, "ba": 3, "surround": 2 },
              "qdj": { "delay": 40, "qsize": 4, "target": 60, "state": 2, "uflow": 3, "rx": 50, "rat": 1 },
              "rtp_loss": { "lost": 5, "codec": 7, "type": 1, "frames": 3, "total_lost": 12, "total_pkts": 100 },
              "vocoder": { "frames": 10, "media_id": 69574, "frame_hdr": 7, "umts_frames": 4, "umts_bfi": 1, "rate": 3 },
              "nas": { "emm": 6, "emm_sub": 0, "mm5g": 1, "mm5g_sub": 2, "gmm": 1, "mm": 3, "reg": 2, "cm_srv": 2, "cm_dom": 3 },
              "nr_rlm": { "t310": 1, "t310_ms": 1000, "is_bler": 25.0, "oos_bler": 12.5 },
              "nr_ntn": { "freq": 400000, "cell_id": 999, "eph_type": 1, "epoch_sfn": 512, "validity_s": 180 },
              "nr_afc": [1, -245],
              "cm_call": { "ev": 94, "st": 2, "type": 1 },
              "esm": { "type": 0, "bid": 5, "st": 1, "rbid": 3, "qci": 8 },
              "l2": { "harq": { "nr_dl": [[0, 3, 0, 0, 3, 0, 0, 0, 27, 51, 1234, 0]] }, "slots": { "nr": [[512, 3, 0, 0, 0, 0, 1, 1, 51, 27, 4, 1234]] }, "rbs": [[1, 4, 1.234, null, 1.2, null]], "beams": { "ssb": [[0, 4, -80.0, -11.0, null, null, 1]] } }
            }
            """.trimIndent(),
        )
        val parsed = DiagStats.parse(raw)
        assertEquals(33, parsed.gsm?.dsc)
        assertEquals(61, parsed.gsm?.bcchArfcn)
        assertEquals(35, parsed.gsm?.bsic)
        assertEquals(4660, parsed.gsm?.cellId)
        assertEquals(22136, parsed.gsm?.lac)
        assertEquals(3, parsed.gsm?.baCount)
        assertEquals(2, parsed.gsm?.surroundCount)
        assertEquals(5L, parsed.rtpLoss?.lost)
        assertEquals(10L, parsed.vocoder?.frames)
        assertEquals(6, parsed.nas?.emm)

        val serialized = parsed.toJson()
        val gsmJson = serialized.getJSONObject("gsm")
        assertEquals(33, gsmJson.getInt("dsc"))
        assertEquals(61, gsmJson.getInt("bcch_arfcn"))
        assertEquals(3, gsmJson.getInt("ba"))
        assertEquals(2, gsmJson.getInt("surround"))
        assertFalse(gsmJson.has("bsic"))
        assertFalse(gsmJson.has("cid"))
        assertFalse(gsmJson.has("lac"))

        for (gone in listOf("l2", "qdj", "nr_rlm", "nr_ntn", "nr_afc", "cm_call")) assertFalse(gone, serialized.has(gone))
        val nas = serialized.getJSONObject("nas")
        assertEquals(listOf("cm_dom", "cm_srv", "emm", "emm_sub"), nas.keys().asSequence().sorted().toList())
        assertEquals(listOf(3, 2, 6, 0), listOf("cm_dom", "cm_srv", "emm", "emm_sub").map(nas::getInt))
        val without = JSONObject(raw.toString()).apply {
            for (gone in listOf("l2", "qdj", "nr_rlm", "nr_ntn", "nr_afc", "cm_call")) remove(gone)
            put("nas", JSONObject("""{ "emm": 6, "emm_sub": 0, "cm_srv": 2, "cm_dom": 3 }"""))
        }
        assertEquals(DiagStats.parse(without), parsed)
        assertEquals(DiagStats.parse(without).toJson().keys().asSequence().sorted().toList(), serialized.keys().asSequence().sorted().toList())

        val text = serialized.toString()
        assertFalse(text.contains("ssrc"))
        assertFalse(text.contains("vsid"))
        assertFalse(text.contains("tmsi"))
        assertFalse(text.contains("guti"))

        val roundTrip = DiagStats.parse(serialized)
        assertNull(roundTrip.gsm?.bsic)
        assertNull(roundTrip.gsm?.cellId)
        assertNull(roundTrip.gsm?.lac)
        assertEquals(parsed.rtpLoss, roundTrip.rtpLoss)
        assertEquals(parsed.vocoder, roundTrip.vocoder)
        assertEquals(parsed.nas, roundTrip.nas)
        val onlyGoneStates = JSONObject(raw.toString()).apply {
            put("nas", JSONObject("""{ "mm5g": 1, "mm5g_sub": 2, "gmm": 1, "mm": 3, "reg": 2 }"""))
        }
        assertNull(DiagStats.parse(onlyGoneStates).nas)
        assertFalse(DiagStats.parse(onlyGoneStates).toJson().has("nas"))
        assertEquals(-45.5, roundTrip.nr.single().rssi!!, 0.001)
        assertEquals(listOf(-45.5, -52.25, null, null), roundTrip.nr.single().rssiRx)
        assertEquals(DiagEsmBearer(0, 5, 1, 3, 8), roundTrip.esmBearer)
        assertEquals(42, roundTrip.gprs?.egprsCValue)
        assertEquals(19, roundTrip.gprs?.gmskMeanBep)
        assertEquals(24, roundTrip.gprs?.psk8MeanBep)
    }

    /** A call whose modem writes no 0x1568 (helper efira-128): packets from RoHC, codec and bytes from the vocoder. */
    @Test
    fun callWithoutRtpLogs() {
        val stats = DiagStats.parse(
            JSONObject(
                """{ "ok": true, "sim": 1, "carriers": [], "nr": [],
                "rtp_down": [1000, 49, 2989, 1, 61, -1, 4.25, 16000, 6553, 1, null, null, 0], "rtp_up": [1000, 50, null, 0, 0, -1, 0.10, 16000, 8704, 0, null, null, 0],
                "speech": ["EVS-SWB 24.4", "EVS-SWB 24.4"], "rohc": [2.5, 7.5] }""",
            ),
        )
        val down = stats.rtpDown!!
        assertNull(down.ssrcText)
        assertEquals(6553L, down.total)
        assertEquals(23.9, down.kbps!!, 0.05)
        assertEquals("EVS-SWB 24.4", stats.speech?.down)
        assertNull(stats.rtpUp!!.kbps)
        assertNull(payloadSize(stats.rtpUp, null))
        assertEquals(61, payloadSize(down, null))
        // Under hf-only=1 the payload is longer than the frame.
        val call = VolteCall("a@x", null, null, CallState.CONNECTED, false, mapOf(112 to "EVS/16000"), 0, 0)
        assertEquals(61, payloadSize(down, call))
        assertNull(payloadSize(down, call.copy(headerFull = setOf(112))))
        assertEquals(62, payloadSize(down.copy(ssrc = 7, payloadBytes = 62), call.copy(headerFull = setOf(112))))
    }
}
