package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.GsmBroadcastTracker
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.qc.toJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** Dimensity 8400 GSM (a GPRS transfer and a call on Telekom.de): RR and RLC/MAC over the air, engineering messages. */
class MtkGsmTest {
    private val lines = javaClass.getResourceAsStream("/mtk/dimensity8400_gsm.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }
    private val layout = MtkLayout.parse(javaClass.getResourceAsStream("/mtk/dimensity8400_gsm_layout.txt")!!.bufferedReader().readLines().asSequence())
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private val messages: List<L3Message> = lines.filter { it.startsWith("OTA ") }.mapIndexed { k, line ->
        val (_, channel, hex) = line.split(' ')
        val id = MtkSignal.channel(channel.toInt(), null)!!
        MtkSignal.log(QcLogRaw(k.toLong(), 1_000L + k, 1, MtkSignal.OTA, MtkSignal.otaPayload(id, ByteArray(0), hexToBytes(hex))))!!
    }

    private val em = lines.filter { it.startsWith("EM ") }.map { hexToBytes(it.removePrefix("EM ")) }
    private fun em(number: Int, state: Int? = null, nth: Int = 0) =
        em.filter { MtkSignal.u32(it, 20).toInt() == number && (state == null || it[60].toInt() == state) }[nth].let { layout.message(number)!! to it }

    @Test
    fun overTheAir() {
        assertEquals(
            listOf(
                "RMAC false null Packet Uplink Ack/Nack", "RMAC true null EGPRS Packet Downlink Ack/Nack", "RR false BCCH System Information Type 13",
                "RR false BCCH System Information Type 3", "RMAC true null Packet Control Acknowledgement", "RR false CCCH Immediate Assignment",
                "RR false SACCH System Information Type 5", "RR true SACCH Measurement Report", "RR false DCCH Ciphering Mode Command",
                "RR true DCCH Ciphering Mode Complete", "RR false DCCH Assignment Command",
            ).sorted(),
            messages.map { "${it.layer.label} ${it.uplink} ${it.channel} ${it.name}" }.sorted(),
        )
        // Each decodes as Qualcomm's do.
        for (message in messages) assertNotNull(message.name, decoder.decode(message))
        // SACCH system information without the pseudo length, as in Qualcomm's log.
        assertEquals(0x06, messages.single { it.name == "System Information Type 5" }.pdu[0].toInt())
    }

    @Test
    fun whatTheBroadcastAndTheTransferSay() {
        val broadcast = GsmBroadcastTracker()
        for (message in messages) broadcast.on(message)
        val heard = broadcast.snapshot()[0]!!
        val cell = heard.cells.values.single()
        assertEquals("24 4 true", "${cell.radioLinkTimeout} ${cell.rxLevAccessMin} ${cell.neci}")
        assertNotNull(heard.gprs)
        // The phone's Ack/Nack gives the downlink TFI.
        assertNotNull(heard.link?.dlTfi)
    }

    /**
     * The cell identity from RR ("GSM RR Location Area ID Info"). The logs have no such record, so this is a real
     * message header with the cell's values from SI 3, SI 6 and MM: 262-01, LAC 0x4914, CI 20254 (MM: 2 6 2 / 0 1 15 /
     * 49 14).
     */
    private fun lai(vararg body: Int): Pair<MtkLayout.Message, ByteArray> {
        val record = em(17143, state = 5).second.copyOfRange(0, 60) + ByteArray(24).also { b -> body.forEachIndexed { k, v -> b[k] = v.toByte() } }
        java.nio.ByteBuffer.wrap(record).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(20, 17141)
        return layout.message(17141)!! to record
    }

    @Test
    fun theCellsIdentityAsRrNamesIt() {
        val told = lai(2, 6, 2, 0, 1, 0x0F, 0x49, 0x14, 0x1E, 0x4F, 0, 1, 0, 0)
        assertEquals("262 01 18708 20254", MtkGsm.identity(told)!!.let { "${it.mcc} ${it.mnc} ${it.lac} ${it.cellId}" })
        // Three-digit MNC; null when the modem has nothing (0xFF).
        assertEquals("310 260", MtkGsm.identity(lai(3, 1, 0, 2, 6, 0, 0x12, 0x34, 1, 0))!!.let { "${it.mcc} ${it.mnc}" })
        assertNull(MtkGsm.identity(lai(*IntArray(10) { 0xFF })))
        // Applied to the cell, replacing Android's values.
        val primary = RadioCell(rat = Rat.GSM, role = CellRole.PRIMARY, mcc = "262", mnc = "01", tac = 1, cellId = 2, arfcn = 71, rssi = -61.0)
        val reading = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "SIM", NetworkMode.GSM, listOf(primary)))))
        val after = MediatekSource.withGsm(reading, mapOf(1 to mapOf(MtkGsm.MEASUREMENT to em(17143, state = 5), MtkGsm.LAI to told)))
        assertEquals("262-01 18708 20254", after.snapshot.sims[0].primary!!.let { "${it.mcc}-${it.mnc} ${it.tac} ${it.cellId}" })
    }

    @Test
    fun measuredInATransfer() {
        val told = MtkGsm.read(em(17143, state = 5), null)!!
        assertEquals("71 62 -56.75", "${told.arfcn} ${told.bsic} ${told.rxDbm}")
        // Serving cell C1/C2 (dB) first, then neighbours that have them; −250 dBm is the modem's "not measured".
        assertEquals(
            "[[71,53,49,49],[74,48,44,38],[51,41,37,31],[69,26,22,16],[67,24,20,14],[61,22,18,12],[65,13,9,3]]",
            told.gsm.getJSONArray("resel").toString(),
        )
        assertEquals("74/5 51/57 69/6 67/30 61/19 65/56 58/17", told.neighbours.joinToString(" ") { "${it.arfcn}/${it.pci}" })
        assertEquals(1, told.gsm.getInt("ta"))
        assertEquals(13, told.gsm.getInt("tx"))
        assertNull(told.gsm.optJSONObject("ded"))
    }

    /** An older modem names the same channels; its access requests come as 16 bits, 8 or 11 of them sent. */
    @Test
    fun anOlderModemsSignalling() {
        val broadcast = GsmBroadcastTracker()
        val told = javaClass.getResourceAsStream("/mtk/mt6761_gsm.txt")!!.bufferedReader().readLines().filter { !it.startsWith("#") }.mapIndexed { k, line ->
            val (number, hex) = line.split(' ')
            val channel = MtkSignal.channel(number.toInt(), null)!!
            assertEquals(true, MtkSignal.gsm(channel))
            val message = MtkSignal.log(QcLogRaw(k.toLong(), 1_000L + k, 1, MtkSignal.OTA, MtkSignal.otaPayload(channel, ByteArray(0), hexToBytes(hex))))!!
            assertNotNull(message.name, decoder.decode(message))
            broadcast.on(message)
            "${message.layer.label} ${message.uplink} ${message.channel} ${message.name}" to broadcast.snapshot()[0]?.cause
        }
        assertEquals(
            listOf(
                "RR false BCCH System Information Type 3" to null, "RR false BCCH System Information Type 13" to null,
                "RR false BCCH System Information Type 2quater" to null, "RR true RACH Channel Request" to "Location Updating",
                "RR true RACH EGPRS Packet Channel Request" to "Signalling", "RMAC true null Packet Control Acknowledgement" to "Signalling",
                "RMAC false null Packet Uplink Ack/Nack" to "Signalling", "RMAC true null EGPRS Packet Downlink Ack/Nack" to "Signalling",
            ),
            told,
        )
        val heard = broadcast.snapshot()[0]!!
        assertEquals("6 4 true 24 10", heard.cells.values.single().let { "${it.hysteresisDb} ${it.rxLevAccessMin} ${it.neci} ${it.radioLinkTimeout} ${it.t3212}" })
        assertEquals("19 31 7", "${heard.link?.dlTfi} ${heard.link?.pskMeanBep} ${heard.link?.pskCvBep}")
        // LTE's channels stay with the trace names.
        assertEquals(false, MtkSignal.gsm(701) || MtkSignal.gsm(801))
    }

    /** Recorded: MCS-5 both ways on one timeslot, the downlink's last block in MCS-1, and nothing once both TBFs are gone. */
    @Test
    fun edgeTransferOfAnOlderModem() {
        val recorded = javaClass.getResourceAsStream("/mtk/mt6761_gprs.txt")!!.bufferedReader().readLines()
        val older = MtkLayout.parse(recorded.asSequence().filter { !it.startsWith("EM ") })
        fun gprs(stage: String): com.efira.app.modem.qc.DiagGprs? {
            val sent = recorded.filter { it.startsWith("EM $stage ") }.map { hexToBytes(it.substringAfterLast(' ')) }
                .map { bytes -> older.message((bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8))!! to bytes }
            val told = MtkGsm.read(em(17143, state = 5), null, sent.single { it.first.name == MtkGsm.BLK_INFO }, sent.single { it.first.name == MtkGsm.TBF_INFO })!!
            val stats = org.json.JSONObject().put("ms", 1000).put("carriers", org.json.JSONArray()).put("gsm", told.gsm).also { o -> told.gprs?.let { o.put("gprs", it) } }
            return com.efira.app.modem.qc.DiagStats.parse(stats).gprs
        }
        val busy = gprs("BUSY")!!
        assertEquals("11 11 31 7 31 7", "${busy.dlCodingScheme} ${busy.ulCodingScheme} ${busy.gmskMeanBep} ${busy.gmskCvBep} ${busy.psk8MeanBep} ${busy.psk8CvBep}")
        assertEquals("5 [1] true 128", busy.dlTbf!!.let { "${it.tfi} ${it.timeslotList} ${it.egprs} ${it.window}" })
        assertEquals("11 [1] true 192", busy.ulTbf!!.let { "${it.tfi} ${it.timeslotList} ${it.egprs} ${it.window}" })
        assertEquals("1 1 24.2", "${busy.dlTimeslots} ${busy.ulTimeslots} ${busy.ulRlcKbps}")
        // The session's block counters are no rate.
        assertEquals("null null", "${busy.dlBlocks} ${busy.ulBlocks}")
        val last = gprs("LAST")!!
        assertEquals("7 5 9.5", "${last.dlCodingScheme} ${last.dlTbf!!.tfi} ${last.dlRlcKbps}")
        assertNull(gprs("DONE"))
        // Its cell selection message has neither NECI nor the radio link timeout: they stay unknown, also in a log.
        val select = hexToBytes(recorded.single { it.startsWith("EM SELECT ") }.substringAfterLast(' '))
        val parameters = MtkGsm.selection(older.message(16150)!! to select)!!
        assertEquals("[6,4,null,null]", parameters.toString())
        val stats = org.json.JSONObject().put("ms", 1000).put("carriers", org.json.JSONArray()).put("gsm", org.json.JSONObject().put("select", parameters))
        val read = com.efira.app.modem.qc.DiagStats.parse(stats)
        assertEquals(com.efira.app.modem.qc.GsmSelection(6, 4, null, null), read.gsm!!.selection)
        assertEquals(read.gsm!!.selection, com.efira.app.modem.qc.DiagStats.parse(read.toJson()).gsm!!.selection)
    }

    @Test
    fun measuredInACall() {
        val told = MtkGsm.read(em(17143, state = 6, nth = 1), em(17142))!!
        val stats = com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject().put("ms", 1000).put("carriers", org.json.JSONArray()).put("gsm", told.gsm))
        val gsm = stats.gsm!!
        val channel = gsm.dedicated!!
        assertEquals("52 52 0 0 0 8 24", "${channel.rxLevFull} ${channel.rxLevSub} ${channel.rxQualFull} ${channel.rxQualSub} ${channel.timingAdvance} ${channel.txLevel} ${channel.radioLinkCounter}")
        assertEquals("25.0 27", "${gsm.ci} ${gsm.txDbm}")
        // C1 and C2 are meaningless in a call.
        assertEquals(emptyList<Any>(), gsm.reselection)
    }

    @Test
    fun besideAndroidsCells() {
        val primary = RadioCell(rat = Rat.GSM, role = CellRole.PRIMARY, arfcn = 71, rssi = -61.0)
        val known = RadioCell(rat = Rat.GSM, role = CellRole.NEIGHBOUR, arfcn = 74, rssi = -70.0)
        val unheard = RadioCell(rat = Rat.GSM, role = CellRole.NEIGHBOUR, arfcn = 99, rssi = -95.0)
        val sim = SimRadio(1, 0, "SIM", NetworkMode.GSM, listOf(primary, known, unheard))
        val reading = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(sim)))
        val call = MtkCall().also { it.speech(layout.message(17511)!!, speech(32, 34, 1)) }
        val after = MediatekSource.withGsm(reading, mapOf(1 to mapOf(MtkGsm.MEASUREMENT to em(17143, state = 5))), mapOf(1 to call))
        val cells = after.snapshot.sims[0].cells
        assertEquals("PRIMARY 71 62 -56.75", cells[0].let { "${it.role} ${it.arfcn} ${it.pci} ${it.rssi}" })
        // Neighbours come from the modem: Android's 74 gets the modem's level and BSIC; 99 (not measured) is dropped.
        assertEquals(7, cells.count { it.role == CellRole.NEIGHBOUR })
        assertEquals("5 -62.0", cells.single { it.arfcn == 74 }.let { "${it.pci} ${it.rssi}" })
        assertEquals(0, cells.count { it.arfcn == 99 })
        // A 2G call's codec comes from the speech frames alone.
        assertEquals("AMR-WB 12.65 AMR-WB 6.60", after.snapshot.sims[0].diag!!.speech!!.let { "${it.down} ${it.up}" })
        assertEquals(setOf(0), after.stats.keys)
        // A report for another cell (Android has moved on) is ignored.
        val moved = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(sim.copy(cells = listOf(primary.copy(arfcn = 80))))))
        assertNull(MediatekSource.withGsm(moved, mapOf(1 to mapOf(MtkGsm.MEASUREMENT to em(17143, state = 5)))).snapshot.sims[0].diag)
    }

    @Test
    fun gprsTbfBlkL1RxAndFallbackWithoutLayout() {
        fun agent(emInfo: Int, bodySize: Int, write: (java.nio.ByteBuffer) -> Unit): Pair<MtkLayout.Message, ByteArray> {
            val total = 60 + bodySize
            val bytes = ByteArray(total)
            bytes[0] = 0x13
            bytes[1] = (total and 0xFF).toByte()
            bytes[2] = ((total shr 8) and 0xFF).toByte()
            bytes[3] = ((total shr 16) and 0xFF).toByte()
            bytes[4] = 0x28
            val buf = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            buf.putInt(24, bodySize + 8)
            buf.putInt(56, emInfo)
            write(buf)
            return MtkEmFallback.resolveAgent(bytes)!! to bytes
        }
        // Real Dimensity 8400 EM measurement report decoded purely by MtkEmFallback (no md1_mdmlayout).
        val realMeasBytes = em(17143, state = 5).second
        val fallbackMeas = MtkEmFallback.resolveAgent(realMeasBytes)!! to realMeasBytes
        assertEquals(MtkGsm.MEASUREMENT, fallbackMeas.first.name)
        val blk = agent(11, 152) { b ->
            b.put(60 + 0, 7) // MCS-7 (UL) -> 13
            b.put(60 + 11, 45) // C-value
            b.put(60 + 14, 9) // MCS-9 (DL) -> 15
            b.put(60 + 21, 27); b.put(60 + 22, 14); b.put(60 + 23, 6); b.put(60 + 24, 9) // BEP levels; 9 is past CV's 7
            b.putInt(60 + 56, 6) // BLER 6%
            b.putInt(60 + 60, 120) // rlc_dl_rx
            b.putInt(60 + 64, 40) // rlc_ul_tx
            b.putInt(60 + 72, 5) // rlc_ul_retx_rate 5%
            b.putInt(60 + 76, 48_000) // 48.0 kbps UL
            b.putInt(60 + 80, 184_500) // 184.5 kbps DL
        }
        val tbf = agent(12, 32) { b ->
            b.put(60 + 0, 1) // EGPRS
            b.put(60 + 1, 1); b.put(60 + 3, 0x0C); b.put(60 + 8, 5); b.putShort(60 + 14, 256)
            b.put(60 + 16, 2); b.put(60 + 18, 0xF0.toByte()); b.put(60 + 21, 11); b.putShort(60 + 24, 512)
            b.put(60 + 28, 4); b.put(60 + 29, 2)
        }
        val l1Rx = agent(951, 24) { b ->
            b.putShort(60 + 6, -63)
            b.putInt(60 + 12, java.lang.Float.floatToRawIntBits(18.6f))
        }
        // Offline seed without Android cells: seedLegacy + withGsm produces both GSM and GPRS diagnostics.
        val emptySim = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "", NetworkMode.NONE, emptyList()))))
        val map = mapOf(MtkGsm.MEASUREMENT to fallbackMeas, MtkGsm.BLK_INFO to blk, MtkGsm.TBF_INFO to tbf, MtkGsm.L1_RX to l1Rx)
        val out = MediatekSource.withGsm(MediatekSource.seedLegacy(emptySim, mapOf(1 to map)), mapOf(1 to map)).snapshot.sims.single()
        assertEquals(71, out.primary!!.arfcn)
        assertEquals(18.6, out.diag!!.gsm!!.ci!!, 0.01)
        val gprs = out.diag!!.gprs!!
        assertEquals("4 2 15 13 184.5 48.0 6.0 5.0", "${gprs.dlTimeslots} ${gprs.ulTimeslots} ${gprs.dlCodingScheme} ${gprs.ulCodingScheme} ${gprs.dlKbps} ${gprs.ulKbps} ${gprs.llcBler} ${gprs.rlcRetx}")
        assertEquals("27 6 14 null", "${gprs.gmskMeanBep} ${gprs.gmskCvBep} ${gprs.psk8MeanBep} ${gprs.psk8CvBep}")
        assertEquals("11 true 512", "${gprs.dlTbf!!.tfi} ${gprs.dlTbf!!.egprs} ${gprs.dlTbf!!.window}")
        // GPRS (CS-1 to 4) measures no bit error probability: its fields are no reading. Without a TBF message a 2 may be
        // CS-2 or MCS-2: neither is told.
        fun coded(vararg more: Pair<String, Pair<MtkLayout.Message, ByteArray>>) = blk.second.copyOf().also { it[60 + 14] = 2 }
            .let { mapOf(MtkGsm.MEASUREMENT to fallbackMeas, MtkGsm.BLK_INFO to (blk.first to it), *more) }
            .let { MediatekSource.withGsm(MediatekSource.seedLegacy(emptySim, mapOf(1 to it)), mapOf(1 to it)).snapshot.sims.single().diag!!.gprs!! }
            .let { "${it.dlCodingScheme} ${it.gmskMeanBep} ${it.psk8MeanBep}" }
        assertEquals("2 null null", coded(MtkGsm.TBF_INFO to (tbf.first to tbf.second.copyOf().also { it[60] = 0 })))
        assertEquals("null null null", coded())
        assertEquals("5 true 256", "${gprs.ulTbf!!.tfi} ${gprs.ulTbf!!.egprs} ${gprs.ulTbf!!.window}")

        // A call's codec is the one the speech codec message names (here AMR-WB), whatever the measurement report's AMR
        // fields say: they are not read, nor its DTX flag.
        val dedBytes = em(17143, state = 6, nth = 1).second.copyOf()
        dedBytes[60 + 712] = 1 // amr_info_valid
        dedBytes[60 + 718] = 0x55 // acs
        dedBytes[60 + 720] = 1 // dl_dtx_used
        dedBytes[60 + 723] = 7 // amr_ul_mode
        dedBytes[60 + 724] = 5 // amr_dl_mode
        val call = MtkCall().also { it.speech(layout.message(17511)!!, speech(32, 34, 1)) }
        val dedicated = mapOf(MtkGsm.MEASUREMENT to (MtkEmFallback.resolveAgent(dedBytes)!! to dedBytes), MtkGsm.RADIO_LINK to (MtkEmFallback.resolveAgent(em(17142).second)!! to em(17142).second))
        val inCall = MediatekSource.withGsm(MediatekSource.seedLegacy(emptySim, mapOf(1 to dedicated)), mapOf(1 to dedicated), mapOf(1 to call)).snapshot.sims.single().diag!!
        assertNotNull(inCall.gsm!!.dedicated)
        assertNull(inCall.gsm!!.dedicated!!.dtx)
        assertNull(inCall.gsm!!.speech)
        assertEquals("AMR-WB 12.65 AMR-WB 6.60", inCall.speech!!.let { "${it.down} ${it.up}" })

        // Whole SIP (em_info == 107) via MtkEmFallback without md1_mdmlayout.
        val sipText = "SIP/2.0 200 OK\r\nCSeq: 1 REGISTER\r\nCall-ID: test@ims\r\n\r\n"
        val sipBytes = ByteArray(228) + sipText.toByteArray()
        sipBytes[0] = 0x13
        sipBytes[1] = (sipBytes.size and 0xFF).toByte()
        sipBytes[2] = ((sipBytes.size shr 8) and 0xFF).toByte()
        java.nio.ByteBuffer.wrap(sipBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            putInt(24, 168); putInt(28, 8 + sipText.length); putInt(56, 107)
        }
        sipBytes[198] = 1 // DL
        sipBytes[216] = 0 // SIM 1
        val sipLayout = MtkEmFallback.resolveAgent(sipBytes)!!
        val (sipSim, sipPayload) = MtkSignal.sipMessage(sipLayout, sipBytes)!!
        assertEquals(1, sipSim)
        val l3 = MtkSignal.log(QcLogRaw(1, 0, sipSim, MtkSignal.SIP, sipPayload))!!
        assertEquals("200 OK REGISTER false", "${l3.name} ${l3.detail} ${l3.uplink}")
    }

    /** The selected cell's parameters and the link counter's start, of real messages; the cell's SI 3 says the same. */
    @Test
    fun theSelectedCellsParameters() {
        fun agent(info: Int, body: String): Pair<MtkLayout.Message, ByteArray>? {
            val bytes = ByteArray(60) + hexToBytes(body)
            bytes[0] = 0x13
            bytes[24] = (bytes.size - 52).toByte()
            bytes[56] = info.toByte()
            return MtkEmFallback.resolveAgent(bytes)?.let { it to bytes }
        }
        val sim = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "", NetworkMode.NONE, emptyList()))))
        fun gsm(state: Int, vararg more: Pair<MtkLayout.Message, ByteArray>?): org.json.JSONObject {
            val mine = (listOf(em(17143, state)) + more.map { it!! }).associateBy { it.first.name }
            return org.json.JSONObject(MediatekSource.withGsm(MediatekSource.seedLegacy(sim, mapOf(1 to mine)), mapOf(1 to mine)).stats.getValue(0)).getJSONObject("gsm")
        }
        val broadcast = GsmBroadcastTracker().also { for (message in messages) it.on(message) }.snapshot()[0]!!.cells.values.single()
        assertEquals("6 4 true 24", broadcast.let { "${it.hysteresisDb} ${it.rxLevAccessMin} ${it.neci} ${it.radioLinkTimeout}" })
        assertEquals("[6,4,1,24]", gsm(5, agent(0, "0605040001010118")).getJSONArray("select").toString())
        // The number has a larger message too, which is not it.
        assertNull(agent(0, "0605040001010118" + "00".repeat(732)))
        // In a call the counter starts from the channel's own timeout, 45 here, not from the 24 of SI 3.
        val link = gsm(6, agent(5, "2d002d000000010047000300")).getJSONObject("ded")
        assertEquals("45 45", "${link.getInt("rlt")} ${link.getInt("rlt_max")}")
    }

    /** A Dimensity speech codec message (UL, DL, network at bytes 60–62). */
    private fun speech(up: Int, down: Int, network: Int) = ByteArray(72).also { it[60] = up.toByte(); it[61] = down.toByte(); it[62] = network.toByte() }
}
