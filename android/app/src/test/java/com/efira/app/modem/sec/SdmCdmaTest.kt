package com.efira.app.modem.sec

import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** CDMA2000 items (group 0x0B) in the layouts of the modem's field tables: no CDMA network has been read yet. */
class SdmCdmaTest {
    private class Out {
        val stream = ByteArrayOutputStream()
        fun u8(v: Int) = apply { stream.write(v and 0xFF) }
        fun u16(v: Int) = apply { u8(v); u8(v shr 8) }
        fun u32(v: Int) = apply { u16(v); u16(v shr 16) }
        fun bytes() = stream.toByteArray()
    }

    /** Big-endian bit fields, as C.S0005 lays a message out. */
    private class Bits {
        private val bits = ArrayList<Boolean>()
        fun put(value: Long, count: Int) = apply { for (k in count - 1 downTo 0) bits += (value shr k) and 1L == 1L }
        val size get() = bits.size
        fun bytes() = ByteArray((bits.size + 7) / 8) { i -> (0 until 8).fold(0) { acc, k -> (acc shl 1) or if (bits.getOrElse(i * 8 + k) { false }) 1 else 0 }.toByte() }
    }

    /** 1x basic info from 5.31: state, RSSI −78, a second RSSI, Ec/Io −6, SINR, PN 168, TX power −5 dBm, FER 1.25 %. */
    private fun oneX(state: Int = 4) = Out().u8(state).u16(-78).u16(-80).u16(-6).u16(9).u32(168).u16(-5).u32(125).bytes()

    /** EV-DO basic info from 5.31: state, RSSI −72, a second RSSI, Ec/Io −3, SINR 7, PN 168, DRC 12, PER 0.5 %, no fingers. */
    private fun evdo(state: Int = 4) = Out().u8(state).u16(-72).u16(-74).u16(-3).u16(7).u32(168).u16(12).u32(50).u8(0).bytes()

    private fun sim(vararg items: Pair<Int, ByteArray>) =
        SdmSimRaw(0, 1, "", true, items.associate { (key, bytes) -> key to SdmItem(100, bytes) })

    private fun read(state: SdmState, icd: Int, vararg items: Pair<Int, ByteArray>) =
        (SdmDecode.reading(SdmRaw(1_000L, icd, listOf(sim(*items))), state) as Reading.Cells).snapshot.sims.single()

    /** The network modes a reading of [items] shows (none if the SIM has nothing to show). */
    private fun modes(state: SdmState, vararg items: Pair<Int, ByteArray>) =
        (SdmDecode.reading(SdmRaw(1_000L, 900, listOf(sim(*items))), state) as? Reading.Cells)?.snapshot?.sims?.map { it.mode }.orEmpty()

    @Test
    fun basicInformationByVersion() {
        val long = SdmCdma.oneX(SdmDecode.Bytes(oneX()), 900)!!
        assertEquals(168, long.pn)
        assertEquals(-5, long.txPower)
        // Before 5.31: state, RSSI, Ec/Io, PN only (9 bytes).
        val short = SdmCdma.oneX(SdmDecode.Bytes(Out().u8(4).u16(-78).u16(-6).u32(168).bytes()), 520)!!
        assertEquals(-6, short.ecio)
        assertEquals(168, short.pn)
        assertNull(short.txPower)
        val hdr = SdmCdma.evdo(SdmDecode.Bytes(Out().u8(4).u16(-72).u16(-3).u32(168).u16(12).u32(50).u8(0).bytes()), 520)!!
        assertEquals(12, hdr.drc)
        assertEquals(50, hdr.perHundredths)
        assertNull(hdr.sinr)
    }

    @Test
    fun a1xReadingWithItsSectorsIdentity() {
        val state = SdmState()
        // Sync Channel (tag 0 on the forward common channel): P_REV 6, MIN_P_REV 1, SID 4183, NID 1, PILOT_PN 168, the
        // long code state, system time, LP_SEC, LTM_OFF, DAYLT, PRAT, CDMA_FREQ 283.
        val sync = Bits().put(6, 8).put(1, 8).put(4183, 15).put(1, 16).put(168, 9).put(0, 42).put(0, 36).put(18, 8).put(0, 6).put(0, 1).put(1, 2).put(283, 11).put(0, 11)
        // System Parameters (tag 90): PILOT_PN, CONFIG_MSG_SEQ, SID, NID, REG_ZONE, TOTAL_ZONES, ZONE_TIMER, MULT_SIDS,
        // MULT_NIDS, BASE_ID 7621, the rest zero.
        val parameters = Bits().put(168, 9).put(3, 6).put(4183, 15).put(1, 16).put(0, 12).put(0, 3).put(0, 3).put(0, 1).put(0, 1).put(7621, 16).put(0, 100)
        fun message(tag: Int, bits: Bits): QcLogRaw {
            val body = bits.bytes()
            val head = Out().u8(0).u8(0).u8(tag).u32(0).u16(bits.size).u16(body.size).bytes()
            return QcLogRaw(1, 1_000, 1, SdmRaw.signalCode(0x0B, 0x30), head + body)
        }
        val syncLog = SdmDecode.log(message(0, sync), state) as L3Message
        assertEquals("Sync Channel", syncLog.name)
        assertEquals(L3Layer.CDMA_1X, syncLog.layer)
        assertEquals("F-CSCH", syncLog.channel)
        assertEquals(false, syncLog.uplink)
        assertEquals("System Parameters", (SdmDecode.log(message(90, parameters), state) as L3Message).name)

        val radio = read(state, 900, SdmRaw.key(0x0B, 0x00) to oneX())
        assertEquals(NetworkMode.CDMA, radio.mode)
        val cell = radio.primary!!
        assertEquals(Rat.CDMA, cell.rat)
        assertEquals(168, cell.pci)
        assertEquals("4183", cell.mnc)
        assertEquals(1, cell.tac)
        assertEquals(7621L, cell.cellId)
        assertEquals(283, cell.arfcn)
        val cdma = radio.diag!!.cdma!!
        assertEquals("Idle", cdma.state)
        assertEquals(-78.0, cdma.rssi!!, 1e-9)
        assertEquals(-6.0, cdma.ecio!!, 1e-9)
        assertEquals(-5.0, cdma.txPower!!, 1e-9)
        assertEquals(1.25, cdma.fer!!, 1e-9)
        assertEquals(283, cdma.channel)

        // Another pilot: the identity heard is another sector's.
        val other = read(state, 900, SdmRaw.key(0x0B, 0x00) to Out().u8(4).u16(-78).u16(-80).u16(-6).u16(9).u32(36).bytes())
        assertEquals(36, other.primary!!.pci)
        assertNull(other.primary!!.mnc)
    }

    @Test
    fun evdoWinsOver1xAndLteOverBoth() {
        val state = SdmState()
        val hybrid = read(state, 900, SdmRaw.key(0x0B, 0x00) to oneX(), SdmRaw.key(0x0B, 0x01) to evdo())
        assertEquals(NetworkMode.EVDO, hybrid.mode)
        assertEquals(Rat.EVDO, hybrid.primary!!.rat)
        val hdr = hybrid.diag!!.evdo!!
        assertEquals("Traffic", hdr.state)
        assertEquals(7.0, hdr.sinr!!, 1e-9)
        assertEquals(12, hdr.drc)
        assertEquals(2457.6, hdr.dlKbps!!, 1e-9)
        assertEquals(0.5, hdr.per!!, 1e-9)
        // 1x's figures beside it.
        assertEquals("Idle", hybrid.diag!!.cdma!!.state)
        // Registration (9) and states past 14 are not counted; EV-DO only in 1…4.
        assertTrue(modes(state, SdmRaw.key(0x0B, 0x00) to oneX(state = 9)).none { it == NetworkMode.CDMA })
        assertTrue(modes(state, SdmRaw.key(0x0B, 0x01) to evdo(state = 5)).none { it == NetworkMode.EVDO })
        // A fresh LTE cell item: the SIM is on LTE.
        val lte = Out().u32(25501).u32(0).u32(1300).u16(99).u16(0).u16(-7050).u16(0).u32(9825).u32(600).u8(0).bytes()
        val onLte = read(state, 900, SdmRaw.key(0x01, 0x00) to Out().u8(0x17).u8(0).u8(2).u32(0).u32(0).bytes(), SdmRaw.key(0x02, 0x02) to lte, SdmRaw.key(0x0B, 0x00) to oneX())
        assertTrue(onLte.mode != NetworkMode.CDMA)
    }

    @Test
    fun evdoMessagesAndTheColorCode() {
        val state = SdmState()
        fun message(protocol: Int, subtype: Int, body: ByteArray, up: Boolean = false) =
            QcLogRaw(1, 1_000, 1, SdmRaw.signalCode(0x0B, 0x31), Out().u8(if (up) 1 else 0).u8(protocol).u16(subtype).u16(0).u16(body.size).bytes() + body)
        // Overhead messages, QuickConfig: MessageID 0, ColorCode 23, the rest.
        val quick = SdmDecode.log(message(15, 0, byteArrayOf(0, 23, 1, 2, 3)), state) as L3Message
        assertEquals("QuickConfig", quick.name)
        assertEquals(L3Layer.EVDO, quick.layer)
        assertEquals(23, read(state, 900, SdmRaw.key(0x0B, 0x01) to evdo()).diag!!.evdo!!.colorCode)
        assertEquals("SectorParameters", (SdmDecode.log(message(15, 0, byteArrayOf(1, 0, 0)), state) as L3Message).name)
        assertEquals("RouteUpdate", (SdmDecode.log(message(14, 0, byteArrayOf(0, 5), up = true), state) as L3Message).name)
        assertEquals("ConfigurationRequest", (SdmDecode.log(message(17, 0, byteArrayOf(0x50, 1)), state) as L3Message).name)
    }

    @Test
    fun shannonOneXMessagesDecodeFullCdma1xTree() {
        val state = SdmState()
        fun message(way: Int, kind: Int, tag: Int, bits: Bits): QcLogRaw {
            val body = bits.bytes()
            val head = Out().u8(way).u8(kind).u8(tag).u32(0).u16(bits.size).u16(body.size).bytes()
            return QcLogRaw(1, 1_000, 1, SdmRaw.signalCode(0x0B, 0x30), head + body)
        }
        val decoder = com.efira.app.modem.asn1.MessageDecoder { error("no schema") }
        val sync = Bits().put(6, 8).put(1, 8).put(4183, 15).put(1, 16).put(168, 9).put(0, 42).put(0, 36).put(18, 8).put(0, 6).put(0, 1).put(1, 2).put(283, 11)
        val syncLog = SdmDecode.log(message(0, 0, 0, sync), state) as L3Message
        assertEquals("F-SYNC:1", syncLog.asnType)
        val syncTree = decoder.decode(syncLog)!!
        assertEquals("4183", syncTree.children.first { it.name == "sid" }.value)
        assertEquals("1", syncTree.children.first { it.name == "nid" }.value)
        assertEquals("283", syncTree.children.first { it.name == "cdmaFreq" }.value)

        val sysParams = Bits().put(168, 9).put(3, 6).put(4183, 15).put(1, 16).put(12, 12).put(2, 3).put(4, 3).put(0, 1).put(0, 1).put(7621, 16)
        val spLog = SdmDecode.log(message(0, 0, 90, sysParams), state) as L3Message
        assertEquals("F-PCH:1", spLog.asnType)
        val spTree = decoder.decode(spLog)!!
        assertEquals("168", spTree.children.first { it.name == "pilotPn" }.value)
        assertEquals("7621", spTree.children.first { it.name == "baseId" }.value)

        // Unmapped tag falls back cleanly to raw payload node without throwing.
        val unknown = SdmDecode.log(message(0, 0, 250, Bits().put(0xAB, 8)), state) as L3Message
        assertNull(unknown.asnType)
        val fallback = decoder.decode(unknown)!!
        assertEquals("AB", fallback.children.first { it.name == "payload" }.value)
    }
}
