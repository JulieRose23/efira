package com.efira.app.modem.log

import com.efira.app.modem.Rat
import com.efira.app.modem.qc.DiagEvent
import com.efira.app.modem.qc.DiagEvents
import com.efira.app.modem.qc.NrRachTrigger
import com.efira.app.modem.qc.NrRachTry
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachConfig
import com.efira.app.modem.qc.RachDelay
import com.efira.app.modem.qc.RachGrant
import com.efira.app.modem.qc.RachLog
import com.efira.app.modem.qc.RachMsg1
import com.efira.app.modem.qc.RachMsg2
import com.efira.app.modem.qc.RachMsg3
import com.efira.app.modem.qc.RachMsg4
import com.efira.app.modem.qc.RachTrigger
import com.efira.app.modem.qc.RadioTick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/** AccessMask: random-access logs and modem event reports, masked and read back. */
class AccessMaskTest {
    private val mask = IdMask(Random(2), KnownIds())
    private val raw = QcLogRaw(5, 1_000, 1, 0, ByteArray(0))

    /** The log's fields as text, without its root sequences. */
    private fun told(log: RachLog): String = log.javaClass.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.name != "root" }.sortedBy { it.name }
        .joinToString { field -> field.isAccessible = true; "${field.name}=${field.get(log)}".replace(Regex("rootSequence=\\w+"), "rootSequence=null") }

    @Test
    fun anAccessReadsBackAsItWas() {
        val config = RachConfig(-104, 2, 28, 52, 10, 64, 18, 23, 6, 3, 12, 620, 5, false, 5, 10)
        val tick = RadioTick(892, 1)
        val logs = listOf(
            RachTrigger(5, 1_000, 1, 2, true, 111, config), RachTrigger(5, 1_000, 1, null, null, null, null),
            RachMsg1(5, 1_000, 1, 10, 507, 357, 7, 8, tick, RadioTick(892, 4), RadioTick(893, 4), 2), RachMsg2(5, 1_000, 1, tick, 3, 37_624),
            RachMsg3(5, 1_000, 1, tick, 4, 2, 5, 1), RachMsg4(5, 1_000, 1, tick, true),
            RachAttemptEnd(5, 1_000, 1, 1, 0, true, 9, -104, 20, 37_624, 3, RachGrant(true, 5, 2, false, true), 12, 19_300, 14, 9, 2, config, 111, 1_300, null),
            NrRachTrigger(5, 1_000, 1, 4, true, 4_660), NrRachTry(5, 1_000, 1, 1, 3, 0, false, true, true, 17, 33, 100, 7, tick, RadioTick(893, 2), 17_000, 4),
            RachDelay(5, 1_000, 1, false, 30), RachDelay(5, 1_000, 1, true, 20),
        )
        for (log in logs) assertEquals(told(log), told(QcDecode.log(AccessMask.rach(raw, log, mask)!!) as RachLog))
        val end = RachAttemptEnd(5, 1_000, 1, 1, 0, true, 9, null, null, null, null, null, null, null, earfcn = 1_300, pci = 429)
        assertEquals(mask.code(Rat.LTE, 429), (QcDecode.log(AccessMask.rach(raw, end, mask)!!) as RachAttemptEnd).pci)
    }

    private fun event(id: Int, vararg bytes: Int): DiagEvent? =
        AccessMask.event(raw.let { QcLogRaw(5, 1_000, 1, DiagEvents.CODE, ByteArray(0)) }, DiagEvent(5, 1_000, 1, id, bytes.map { it.toByte() }.toByteArray()), mask)?.let { QcDecode.log(it) as DiagEvent }

    @Test
    fun aReportNamesItsCellAsTheReadingsDo() {
        // Cell selection on PCI 429, with trailing bytes the app does not read.
        val selected = event(DiagEvents.LTE_NEW_CELL_EXT, 0, 0x14, 0x05, 0, 0, 0xAD, 0x01, 9, 9)!!
        assertEquals(listOf(0, 1300L, mask.code(Rat.LTE, 429), 7), listOf(selected.u8(0), selected.u32(1), selected.u16(5), selected.payload.size))
        val handoff = event(DiagEvents.HS_SERVING_CELL_CHANGE, 1, 2, 1, 2, 100, 0, 101, 0, 1, 2)!!
        assertEquals(listOf(mask.code(Rat.WCDMA, 100), mask.code(Rat.WCDMA, 101)), listOf(handoff.u16(4), handoff.u16(6)))
        assertEquals(0L, event(DiagEvents.EVS_PARAMS, 1, 2, 3, 4, 2, 2, 1, 5, 0, 0, 0)!!.u32(0))
        assertEquals(0x24, event(DiagEvents.RAT_CHANGE, 0x24)!!.u8(0))
        // An RLF event keeps its counts and cause but drops the cell it names (_V2: EARFCN, PCI, global identity).
        val failed = event(DiagEvents.LTE_RLF_STAT_V2, 1, 0, 2, 0, 3, 0, 0x14, 0x05, 0, 0, 0x4D, 0, 1, 2, 3, 4, 5, 6, 7, 8)!!
        assertEquals(listOf(1, 2, 3, 6), listOf(failed.u16(0), failed.u16(2), failed.u16(4), failed.payload.size))
        assertEquals(3, event(DiagEvents.LTE_RLF_STAT, 1, 0, 2, 0, 3, 0)!!.u16(4))
        // An event the app does not read is dropped.
        assertNull(event(1, 1, 2, 3))
    }
}
