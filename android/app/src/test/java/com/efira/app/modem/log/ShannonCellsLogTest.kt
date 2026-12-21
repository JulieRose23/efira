package com.efira.app.modem.log

import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmItem
import com.efira.app.modem.sec.SdmRaw
import com.efira.app.modem.sec.SdmSimRaw
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * A Shannon log of a handover the modem recorded no identity for: live, read back, cut in the middle and anonymous, the new
 * cell has the identity of its SIB1. Made-up cells.
 */
class ShannonCellsLogTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val meta = LogMeta(START, "test", "Maker Model", 37, "Europe/Berlin", chip = "Chip")
    private val dir = Files.createTempDirectory("shannon-cells").toFile().apply { deleteOnExit() }

    private fun bytes(size: Int, vararg words: Pair<Int, Int>) = ByteArray(size).also { all ->
        for ((at, value) in words) for (k in 0 until 4) if (at + k < size) all[at + k] = (all[at + k].toInt() or (value ushr (8 * k))).toByte()
    }

    /** The phone on [pci] of [channel]; the modem's identity record is the first cell's throughout. */
    private fun round(at: Long, pci: Int, channel: Int, ageMs: Int) = SdmRaw(
        at, 900,
        listOf(
            SdmSimRaw(
                0, 1, "SIM", true,
                mapOf(
                    SdmRaw.key(0x01, 0x00) to SdmItem(50, byteArrayOf(0x17)),
                    SdmRaw.key(0x02, 0x02) to SdmItem(ageMs, bytes(29, 0 to 26201, 8 to channel, 12 to pci, 16 to (-6500 and 0xFFFF), 20 to 9500, 24 to 1000)),
                    SdmRaw.key(0x02, 0x50) to SdmItem((at - START).toInt(), bytes(20, 0 to OLD.toInt(), 12 to 26201, 16 to 0xE803, 18 to 3)),
                ),
            ),
        ),
    )

    private fun rrc(number: Long, at: Long, channel: Int, pdu: ByteArray) =
        QcLogRaw(number, at, 1, SdmRaw.signalCode(0x02, 0x52), byteArrayOf(channel.toByte(), 0, pdu.size.toByte(), 0) + pdu)

    /** A SIB1 of network 262-01. */
    private fun sib1(cell: Long, tac: Int): ByteArray {
        val bits = StringBuilder()
        fun put(value: Long, count: Int) { for (i in count - 1 downTo 0) bits.append((value shr i) and 1L) }
        put(0b01, 2) // c1, systemInformationBlockType1
        put(0b000, 3) // no p-Max, tdd-Config, extension
        put(0, 1) // no csg-Identity
        put(0, 3) // one network
        put(1, 1); for (digit in intArrayOf(2, 6, 2)) put(digit.toLong(), 4)
        put(0, 1); for (digit in intArrayOf(0, 1)) put(digit.toLong(), 4)
        put(1, 1) // notReserved
        put(tac.toLong(), 16)
        put(cell, 28)
        while (bits.length < 30 * 8) bits.append('0')
        return ByteArray(30) { bits.substring(it * 8, it * 8 + 8).toInt(2).toByte() }
    }

    /** Twenty seconds on the first cell, a handover, thirty on the second; a reading every half second. */
    private fun drive(file: File): List<String> {
        val state = SdmState()
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), state)
        val shown = ArrayList<String>()
        for (half in 0 until 100) {
            val at = START + half * 500L
            if (half == 40) live.addSignals(listOf(rrc(1, at - 300, 4, hexToBytes(HANDOVER)), rrc(2, at - 200, 3, sib1(NEW, 1001))))
            val raw = if (half <= 40) round(at, 51, 1500, 400) else round(at, 77, 1300, 100)
            val given = SdmDecode.reading(raw, state) as Reading.Cells
            shown += live.addReading(given).let { it as Reading.Cells }.snapshot.sims.single().primary!!.text()
        }
        live.close()
        return shown
    }

    private fun RadioCell.text() = "$pci $cellId/$tac"

    private fun ModemSession.shown(at: Long) = (view(at).reading as Reading.Cells).snapshot.sims.single().primary!!.text()

    @Test
    fun theSib1NamesTheNewCellLiveAndReadBack() {
        val file = File(dir, "drive.mlog")
        val live = drive(file)
        assertEquals(listOf("51 $OLD/1000", "77 $NEW/1001"), live.distinct())
        assertEquals("the reading after the SIB1 is still of the old PCI", 40, live.lastIndexOf("51 $OLD/1000"))

        val back = ModemSession.load(file, decoder)
        assertEquals(live, (0 until 100).map { back.shown(START + it * 500L) })
        assertEquals(listOf(OLD, NEW), back.samplesUpTo(0).map { it.cellId }.distinct())
        assertEquals(listOf(OLD, NEW), back.servedUpTo(0, Long.MAX_VALUE).map { it.value.cellId })
    }

    @Test
    fun aPartCutFromTheMiddleOfItKnowsTheCell() {
        val file = File(dir, "whole.mlog")
        drive(file)
        val session = ModemSession.load(file, decoder)
        val part = File(dir, "part.mlog")
        val from = START + 35_000
        LogCut.write(file, part, from, START + 45_000, session.lead(from, START + 45_000), diag = false)
        val cut = ModemSession.load(part, decoder)
        assertEquals("77 $NEW/1001", cut.shown(from))
        assertEquals(listOf("RRC Connection Reconfiguration", "System Information Block Type 1"), cut.messagesUpTo(0).map { it.name })
        // On the first cell the modem's record is right, and nothing is added.
        assertTrue(session.lead(START + 10_000, START + 15_000).isEmpty())
    }

    @Test
    fun theAnonymousCopyHasTheCellOfTheSib1Too() {
        val file = File(dir, "own.mlog")
        drive(file)
        val copy = File(dir, "anonymous.mlog")
        AnonymousLog.make(file, copy, decoder, Random(7))
        val session = ModemSession.load(copy, decoder)
        val cells = session.servedUpTo(0, Long.MAX_VALUE).map { it.value }
        assertEquals(2, cells.size)
        assertEquals(2, cells.map { it.cellId }.distinct().size)
        for (cell in cells) assertTrue(cell.cellId != null && cell.cellId != OLD && cell.cellId != NEW)
        val sib1 = session.messagesUpTo(0).flatMap { it.facts }.single { it.kind == FactKind.CELL }.cells.single()
        assertEquals(sib1.id, cells[1].cellId)
        assertEquals(sib1.area, cells[1].tac)
        assertNotEquals(1001, cells[1].tac)
    }

    /** Android's own readings (no root) of a handover after which it keeps the first cell's identity, logged on [chip]. */
    private fun withoutRoot(file: File, chip: String) {
        val live = ModemSession.live(file, LogMeta(START, "test", "Maker Model", 37, "Europe/Berlin", chip = chip), ModemProcessor(decoder), SdmState())
        for (step in 0 until 30) {
            val at = START + step * 1_500L
            val cell = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "01", 1000, OLD, if (step < 20) 51 else 77, 1300)
            val snapshot = RadioSnapshot(SourceKind.ANDROID, at, listOf(SimRadio(1, 0, "SIM", NetworkMode.LTE, listOf(cell))))
            live.addReading(CellsRecord(snapshot), Reading.Cells(snapshot))
        }
        live.close()
    }

    @Test
    fun withoutRootAShannonPhoneHidesTheLastCellsIdentity() {
        val shannon = File(dir, "pixel.mlog")
        withoutRoot(shannon, "Google Tensor G4")
        val back = ModemSession.load(shannon, decoder)
        assertEquals("51 $OLD/1000", back.shown(START))
        assertEquals("77 null/null", back.shown(START + 25 * 1_500L))
        val copy = File(dir, "pixel-anonymous.mlog")
        AnonymousLog.make(shannon, copy, decoder, Random(7))
        assertEquals(listOf(true, false), ModemSession.load(copy, decoder).servedUpTo(0, Long.MAX_VALUE).map { it.value.cellId != null })

        val other = File(dir, "other.mlog")
        withoutRoot(other, "QTI SM8850")
        assertEquals("another modem's readings as they were", "77 $OLD/1000", ModemSession.load(other, decoder).shown(START + 25 * 1_500L))
    }

    private companion object {
        const val START = 1_780_000_000_000L
        const val OLD = 650_001L * 256 + 1
        const val NEW = 650_002L * 256 + 7

        /** To EARFCN 1300, PCI 77. */
        const val HANDOVER = "2208209a0514a246800005000000"
    }
}
