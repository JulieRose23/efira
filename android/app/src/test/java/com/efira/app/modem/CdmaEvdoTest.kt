package com.efira.app.modem

import com.efira.app.modem.log.AnonymousLog
import com.efira.app.modem.log.CellsRecord
import com.efira.app.modem.log.ChunkBuilder
import com.efira.app.modem.log.LogFormat
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.LogWriter
import com.efira.app.modem.log.RrcMaskTest
import com.efira.app.modem.log.SignalRecord
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Group
import com.efira.app.modem.qc.L3Kinds
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.LegacyBands
import com.efira.app.modem.qc.NasLocation
import com.efira.app.modem.qc.NasPlmn
import com.efira.app.modem.qc.NasSignal
import com.efira.app.modem.qc.NasSystem
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.QmiHardware
import com.efira.app.modem.qc.QmiHeld
import com.efira.app.modem.qc.QmiReads
import com.efira.app.modem.qc.QmiReply
import com.efira.app.modem.qc.QmiRound
import com.efira.app.modem.qc.QmiSelection
import com.efira.app.modem.qc.cdmaBandFrequency
import com.efira.app.modem.qc.cdmaDownlinkMhz
import com.efira.app.modem.qc.nasCdmaBand
import com.efira.app.modem.qc.toJson
import com.efira.app.ui.modem.bandFrequency
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** End-to-end tests for CDMA2000 1x and 1xEV-DO across bands, QMI, DIAG, L3, forcing, and logging. */
class CdmaEvdoTest {
    private val folder = Files.createTempDirectory("cdma-evdo").toFile().apply { deleteOnExit() }

    private fun tlv(type: Int, vararg bytes: Int) = intArrayOf(type, bytes.size and 0xFF, bytes.size shr 8, *bytes)

    private fun frameBytes(message: Int, vararg values: IntArray): ByteArray {
        val body = intArrayOf(0x02, 4, 0, 0, 0, 0, 0) + values.fold(IntArray(0)) { acc, next -> acc + next }
        val frame = intArrayOf(2, 1, 0, message and 0xFF, (message shr 8) and 0xFF, body.size and 0xFF, body.size shr 8) + body
        return ByteArray(frame.size) { frame[it].toByte() }
    }

    private fun reply(message: Int, vararg values: IntArray): QmiReply = QmiReply.parse(frameBytes(message, *values))

    private fun le16(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF)
    private fun le32(v: Long) = IntArray(4) { ((v shr (8 * it)) and 0xFF).toInt() }
    private fun le64(v: Long) = IntArray(8) { ((v shr (8 * it)) and 0xFF).toInt() }
    private fun ascii3(s: String) = IntArray(3) { s.getOrNull(it)?.code ?: 0xFF }

    /** Encodes MCC+MNC into 3-byte 3GPP BCD PLMN (e.g. 460/00 -> 64 F0 00). */
    private fun bcdPlmn(mcc: String, mnc: String): IntArray {
        val d1 = mcc[0] - '0'
        val d2 = mcc[1] - '0'
        val d3 = mcc[2] - '0'
        val m1 = mnc[0] - '0'
        val m2 = mnc[1] - '0'
        val m3 = if (mnc.length >= 3) mnc[2] - '0' else 0xF
        return intArrayOf((d2 shl 4) or d1, (m3 shl 4) or d3, (m2 shl 4) or m1)
    }

    // ── Channel & band helpers ────────────────────────────────────────────────

    @Test
    fun cdmaFrequencyTables() {
        // CDMA BC0 channel 283: 870.0 + 0.03 * 283 = 878.49 MHz
        assertEquals(878.49, cdmaDownlinkMhz(0, 283)!!, 1e-6)
        // CDMA BC0 extended channel 1013: 870.0 + 0.03 * (1013 - 1023) = 869.70 MHz
        assertEquals(869.70, cdmaDownlinkMhz(0, 1013)!!, 1e-6)
        // CDMA BC1 channel 600: 1930.0 + 0.05 * 600 = 1960.0 MHz
        assertEquals(1960.0, cdmaDownlinkMhz(1, 600)!!, 1e-6)
        // CDMA BC10 channel 476: 851.0 + 0.025 * 476 = 862.9 MHz
        assertEquals(862.9, cdmaDownlinkMhz(10, 476)!!, 1e-6)
        // CDMA BC15 channel 200: 2110.0 + 0.05 * 200 = 2120.0 MHz
        assertEquals(2120.0, cdmaDownlinkMhz(15, 200)!!, 1e-6)
        assertEquals("850 MHz", cdmaBandFrequency(0))
        assertEquals("1900 MHz", cdmaBandFrequency(1))
        assertEquals("1900", bandFrequency("BC1"))
        assertEquals("850", bandFrequency("BC0"))


        assertEquals(0, nasCdmaBand(0))
        assertEquals(15, nasCdmaBand(15))
        assertNull(nasCdmaBand(40))
    }

    // ── QMI NAS: CDMA 1x and 1xEV-DO ─────────────────────────────────────────

    @Test
    fun qmiRoundDecodesCdma1x() {
        val cdmaCamp = intArrayOf(
            1, 3, // domain valid, CS+PS
            0, 0, 0, 0, 0, 0, 0, 0, // srv_cap, roam, forbidden, prl_match
            0, 0, 0, 0, 0, 0, // p_rev, bs_p_rev, ccs
            1, *le16(4132), *le16(64), // sys_id valid: SID=4132, NID=64
            1, *le16(12345), 0, 0, 0, 0, 0, 0, 0, 0, // base_id valid + lat/lon
            0, 0, 0, // packet_zone
            1, *ascii3("310"), *ascii3("004"), // MCC/MNC
        )
        val sysReply = reply(0x004D, tlv(0x10, 2, 2, 0), tlv(0x15, *cdmaCamp))
        val sys = NasSystem.of(sysReply)
        assertTrue(sys.inService(Rat.CDMA))
        val camp = sys.camp(Rat.CDMA)!!
        assertEquals(4132, camp.sid)
        assertEquals(64, camp.tac)
        assertEquals(12345L, camp.cellId)
        assertEquals(NasPlmn("310", "004"), camp.network)

        val sigReply = reply(0x004F, tlv(0x10, (-82) and 0xFF, *le16(-14)))
        val sig = NasSignal.of(sigReply)
        assertEquals(-82, sig.cdmaRssi)
        assertEquals(-7.0, sig.cdmaEcio!!, 1e-6)

        val locReply = reply(0x0043, tlv(0x12, *le16(4132), *le16(64), *le16(12345), *le16(228), *le32(0), *le32(0)))
        val loc = NasLocation.of(locReply)
        assertEquals(228, loc.cdma!!.refPn)

        val rfReply = reply(0x0031, tlv(0x11, 1, 0x01, *le16(0), *le32(283)))
        val round = QmiRound(mapOf(QmiReads.SYS to sysReply, QmiReads.SIG to sigReply, QmiReads.LOC to locReply, QmiReads.RF to rfReply))
        assertEquals(NetworkMode.CDMA, round.mode)
        val cell = round.cells().single()
        assertEquals(Rat.CDMA, cell.rat)
        assertEquals(CellRole.PRIMARY, cell.role)
        assertEquals("310", cell.mcc)
        assertEquals("004", cell.mnc)
        assertEquals(64, cell.tac)
        assertEquals(12345L, cell.cellId)
        assertEquals(228, cell.pci)
        assertEquals(283, cell.arfcn)
        assertEquals(0, cell.band)
        assertEquals("BC0", cell.bandName)
        assertEquals(-82.0, cell.rssi!!, 1e-6)
        assertEquals(-7.0, cell.rsrq!!, 1e-6)
    }

    @Test
    fun qmiRoundDecodesEvdo() {
        val sysReply = reply(0x004D, tlv(0x11, 2, 2, 0), tlv(0x16, 1, 2))
        assertTrue(NasSystem.of(sysReply).inService(Rat.EVDO))

        val sigReply = reply(0x004F, tlv(0x11, (-78) and 0xFF, *le16(-10), 6, *le32(-75L)))
        val sig = NasSignal.of(sigReply)
        assertEquals(-78, sig.evdoRssi)
        assertEquals(-5.0, sig.evdoEcio!!, 1e-6)
        assertEquals(3.0, sig.evdoSinr!!, 1e-6)
        assertEquals(-75, sig.evdoIo)

        val rfReply = reply(0x0031, tlv(0x11, 1, 0x02, *le16(1), *le32(600)))
        val round = QmiRound(mapOf(QmiReads.SYS to sysReply, QmiReads.SIG to sigReply, QmiReads.RF to rfReply))
        assertEquals(NetworkMode.EVDO, round.mode)
        val cell = round.cells().single()
        assertEquals(Rat.EVDO, cell.rat)
        assertEquals(1, cell.band)
        assertEquals("BC1", cell.bandName)
        assertEquals(600, cell.arfcn)
        assertEquals(-78.0, cell.rssi!!, 1e-6)
        assertEquals(-5.0, cell.rsrq!!, 1e-6)
        assertEquals(3.0, cell.sinr!!, 1e-6)
    }

    // ── QMI Forcing (CDMA) ───────────────────────────────────────────────────

    @Test
    fun qmiHardwareSelectionAndForcingForCdma() {
        // Legacy bits: BC0 (bits 0..1) + BC1 (bit 2) + GSM 900 (bit 8) + WCDMA B1 (bit 22)
        val legacyMask = (1L shl 0) or (1L shl 1) or (1L shl 2) or (1L shl 8) or (1L shl 22)
        val capReply = reply(
            0x0045,
            tlv(0x01, *le64(legacyMask)),
            tlv(0x10, *le64(1L shl 0)), // LTE B1
            tlv(0x11, *le64((1L shl 0) or (1L shl 5))), // a TD-SCDMA word: not read
        )
        val hw = QmiHardware.of(capReply)!!
        assertEquals(setOf(0, 1), hw.cdma)
        assertEquals(setOf(BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM, BandFamily.CDMA), BandFamily.entries.filterTo(HashSet()) { hw.bands(it).isNotEmpty() })

        // Selection: CDMA + EVDO + GSM + WCDMA + LTE, and bit 0x20, which is no technology of the app.
        val selReply = reply(
            0x0034,
            tlv(0x11, *le16(0x003F)),
            tlv(0x12, *le64(legacyMask)),
            tlv(0x15, *le64(1L shl 0)),
            tlv(0x1A, *le64((1L shl 0) or (1L shl 5))),
        )
        val sel = QmiSelection.of(selReply)!!
        assertEquals(setOf(Rat.CDMA, Rat.EVDO, Rat.GSM, Rat.WCDMA, Rat.LTE), sel.technologies)
        assertEquals(setOf(0, 1), LegacyBands.bands(BandFamily.CDMA, sel.legacy!!))

        val state = QmiHeld(sel, hw, emptyList(), null, null).forcing()!!
        assertTrue(Rat.CDMA in state.available)
        assertTrue(Rat.EVDO in state.available)
        assertTrue(BandFamily.CDMA in state.families)
        assertEquals(setOf(0, 1), state.allowed(BandFamily.CDMA))
        assertFalse(state.forced(BandFamily.CDMA))
    }

    // ── DiagStats, DiagStatsJson ─────────────────────────────────────────────

    @Test
    fun diagStatsRoundtrip() {
        val rawJson = """{
            "ms":1000,"carriers":[],"nr":[],
            "cdma":{"band":0,"ch":283,"pn":156,"rssi":-81.5,"rssi_rx":[-81.5,-84.0],"tx":4.5,"ecio":-6.5,"fer":0.5,"rc":3,"state":"TRAFFIC","pilots":[[156,-6.5,0,0,283],[312,-11.0,1,0,283]]},
            "evdo":{"band":1,"ch":600,"pn":204,"rssi":-76.25,"rssi_rx":[-76.25,-79.5],"tx":2.25,"tx_open":-55.0,"tx_closed":1.5,"tx_pilot":-3.0,"sinr":4.5,"per":1.2,"drc":10,"dl_kbps":1843.2,"state":"CONNECTED","session":"OPEN","hybrid":true,"color":7,"pilots":[[204,-4.5,0,1,600],[408,-12.5,2,1,600]]}
        }"""
        val parsed = DiagStats.parse(JSONObject(rawJson))
        val cdma = parsed.cdma!!
        assertEquals(0, cdma.band)
        assertEquals(283, cdma.channel)
        assertEquals(156, cdma.pn)
        assertEquals(-81.5, cdma.rssi!!, 1e-6)
        assertEquals(listOf(-81.5, -84.0), cdma.rssiRx)
        assertEquals(2, cdma.pilots.size)

        val evdo = parsed.evdo!!
        assertEquals(1, evdo.band)
        assertEquals(1843.2, evdo.dlKbps!!, 1e-6)
        assertEquals(true, evdo.hybrid)
        assertEquals(7, evdo.colorCode)
        assertEquals("OPEN", evdo.sessionState)

        // JSON roundtrip with identity masking rewrites the PN codes
        val maskedJson = parsed.toJson { _, code -> (code + 7) % 512 }
        val reparsed = DiagStats.parse(maskedJson)
        assertEquals(163, reparsed.cdma!!.pn)
        assertEquals(211, reparsed.evdo!!.pn)

        // A "tdscdma" object from an older helper is ignored: read as without it, and not written back.
        val older = JSONObject(rawJson).put("tdscdma", JSONObject("""{"uarfcn":10080,"cpi":44,"rscp":-78.0,"cid":65537,"cells":[[10080,44,-78.0,0,null]]}"""))
        assertEquals(parsed, DiagStats.parse(older))
        assertFalse(DiagStats.parse(older).toJson().has("tdscdma"))
    }

    // ── L3 Signalling & Structured Decoder ───────────────────────────────────

    @Test
    fun l3ParsesCdmaAndEvdoMessages() {
        val cdmaReg = L3.parse(1, 1000L, 0, L3.CDMA_1X_ACCESS, byteArrayOf(0x01, 0x22, 0x33))!!
        assertEquals(L3Layer.CDMA_1X, cdmaReg.layer)
        assertEquals(true, cdmaReg.uplink)
        assertEquals("R-ACH", cdmaReg.channel)
        assertEquals("Registration", cdmaReg.name)
        assertEquals(L3Group.CDMA, L3Kinds.of(cdmaReg).group)

        val cdmaPage = L3.parse(2, 1001L, 0, L3.CDMA_1X_PAGING, byteArrayOf(0x01, 0x44, 0x55))!!
        assertEquals(false, cdmaPage.uplink)
        assertEquals("System Parameters", cdmaPage.name)

        val evdoAc = L3.parse(3, 1002L, 0, L3.EVDO_SIG_FWD, byteArrayOf(0x0C, 0x01, 0x07, 0x00))!!
        assertEquals(L3Layer.EVDO, evdoAc.layer)
        assertEquals(true, evdoAc.uplink)
        assertEquals("1xEV-AC", evdoAc.channel)
        assertEquals("1xEV", evdoAc.layer.label)
        assertEquals("CDMA", cdmaReg.layer.label)
        assertEquals("ConnectionRequest", evdoAc.name)
        assertEquals(L3Group.CDMA, L3Kinds.of(evdoAc).group)

        // MessageDecoder produces a readable structured tree for CDMA / EV-DO messages
        val tree = RrcMaskTest.decoder.decode(cdmaReg)
        assertNotNull(tree)
        assertTrue(tree!!.children.any { it.name == "channel" && it.value == "R-ACH" })
        assertTrue(tree.children.any { it.name == "messageType" && it.value!!.startsWith("0x01") })

        // A TD-SCDMA RRC log (0xD0E3) is no message.
        assertNull(L3.parse(4, 1003L, 0, 0xD0E3, byteArrayOf(1, 9, 4, 0, 0, 1, 0x10, 0x20, 0x30)))
    }

    // ── .mlog Roundtrip & AnonymousLog Masking ───────────────────────────────

    @Test
    fun mlogRoundtripAndAnonymizationForCdmaAndEvdo() {
        val at = 1_780_000_000_000L
        val statsJson = """{"ms":1000,"carriers":[],"nr":[],
            "cdma":{"band":0,"ch":283,"pn":156,"rssi":-81.5,"ecio":-6.5,"pilots":[[156,-6.5,0,0,283]]}}"""
        val cdmaCell = RadioCell(rat = Rat.CDMA, role = CellRole.PRIMARY, mcc = "310", mnc = "004", tac = 64, cellId = 12345L, pci = 156, arfcn = 283, band = 0, rssi = -81.5, rsrq = -6.5)
        val evdoCell = RadioCell(rat = Rat.EVDO, role = CellRole.PRIMARY, mcc = "310", mnc = "004", tac = 64, cellId = 54321L, pci = 204, arfcn = 600, band = 1, rssi = -78.0, rsrq = -5.0, sinr = 3.0)
        val source = File(folder, "cdma_evdo.mlog")
        LogWriter(source, LogMeta(at, "test", "Device", 35, "UTC")).use { writer ->
            val builder = ChunkBuilder()
            builder.add(
                CellsRecord(
                    RadioSnapshot(
                        SourceKind.QUALCOMM, at + 100,
                        listOf(
                            SimRadio(1, 0, "Carrier A", NetworkMode.CDMA, listOf(cdmaCell)),
                            SimRadio(2, 1, "Carrier B", NetworkMode.EVDO, listOf(evdoCell)),
                        ),
                    ),
                    mapOf(0 to statsJson),
                ),
            )
            builder.add(SignalRecord(QcLogRaw(1, at + 200, 0, L3.CDMA_1X_ACCESS, byteArrayOf(0x01, 0x22, 0x33))))
            builder.add(SignalRecord(QcLogRaw(2, at + 210, 0, L3.EVDO_SIG_FWD, byteArrayOf(0x00, 0x01, 0x44))))
            writer.seal(builder.seal()!!.pack())
        }

        // Plain .mlog roundtrip preserves both RATs and NetworkModes
        val opened = LogFormat.open(source)
        val rawRecords = opened.chunks.flatMap { LogFormat.records(source, it) }
        val rawCells = rawRecords.first() as CellsRecord
        assertEquals(listOf(NetworkMode.CDMA, NetworkMode.EVDO), rawCells.snapshot.sims.map { it.mode })
        assertEquals(listOf(Rat.CDMA, Rat.EVDO), rawCells.snapshot.sims.map { it.primary!!.rat })

        // Anonymized copy masks IDs and PNs, and drops raw CDMA / 1xEV OTA signalling
        val anon = File(folder, "cdma_evdo_anon.mlog")
        AnonymousLog.make(source, anon, RrcMaskTest.decoder, Random(42))
        val anonOpened = LogFormat.open(anon)
        val anonRecords = anonOpened.chunks.flatMap { LogFormat.records(anon, it) }
        assertEquals(1, anonRecords.size)
        val maskedCells = anonRecords.single() as CellsRecord
        val mCdma = maskedCells.snapshot.sims[0].primary!!
        assertNotEquals(12345L, mCdma.cellId)
        assertNotEquals(64, mCdma.tac)
        assertNotEquals(156, mCdma.pci)
        val maskedStats = DiagStats.parse(JSONObject(maskedCells.stats.getValue(0)))
        assertEquals(mCdma.pci, maskedStats.cdma!!.pn)
    }
}
