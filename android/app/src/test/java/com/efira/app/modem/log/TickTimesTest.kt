package com.efira.app.modem.log

import com.efira.app.modem.qc.QcLogRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Signalling timed by the modem's clock: what it kept from before the session, live messages left alone. Made-up data. */
class TickTimesTest {
    private val start = 1_800_000_000_000L
    private var number = 0L

    /** A message that happened at [real] and arrived at [arrived]; the modem clock read [base] at [start]. */
    private fun raw(real: Long, arrived: Long = real, base: Long = 1_000_000L, sim: Int = 1) =
        QcLogRaw(number++, arrived, sim, 0x6108, byteArrayOf(), ((base + (real - start) * TickTimes.TICKS_A_SECOND / 1000) and 0xFFFF_FFFFL))

    @Test
    fun keptMessagesGetTheirOwnTimesOnceALiveOneArrives() {
        val times = TickTimes()
        // Handed over by kind (SIM 2 first), all stamped at the start; the oldest an hour back.
        val kept = listOf(raw(start - 40_000, start, sim = 2), raw(start - 3_600_000, start), raw(start - 61_000, start), raw(start - 1_500, start))
        assertTrue(times.signals(kept).isEmpty())
        assertTrue(times.reading(start + 1_000).isEmpty())
        val out = times.signals(listOf(raw(start + 1_200)))
        assertEquals(listOf(start - 3_600_000, start - 61_000, start - 40_000, start - 1_500, start + 1_200), out.map { it.at })
        // Later live messages, up to half a second late, keep their arrival times.
        val next = listOf(raw(start + 5_000, start + 5_400), raw(start + 5_100))
        assertEquals(listOf(start + 5_400, start + 5_100), times.signals(next).map { it.at })
        // A kept one later in the session (the helper restarted) is timed by the clock already read.
        assertEquals(listOf(start - 20_000), times.signals(listOf(raw(start - 20_000, start + 9_000))).map { it.at })
    }

    @Test
    fun withNothingLiveTheKeptOnesStayAsTheyCame() {
        val times = TickTimes()
        // A registration 22 s before the session: its newest message would set the clock 22 s wrong.
        val kept = listOf(raw(start - 23_000, start), raw(start - 22_500, start))
        assertTrue(times.signals(kept).isEmpty())
        assertTrue(times.reading(start + 4_000).isEmpty())
        assertEquals(listOf(start, start), times.reading(start + 5_000).map { it.at })
        // The next batch before a live message comes as it came too.
        assertEquals(listOf(start + 600), times.signals(listOf(raw(start - 10_000, start + 600))).map { it.at })
        // A live one minutes later sets the clock for what follows.
        assertEquals(listOf(start + 300_000), times.signals(listOf(raw(start + 300_000))).map { it.at })
        assertEquals(listOf(start + 290_000), times.signals(listOf(raw(start + 290_000, start + 305_000))).map { it.at })
    }

    @Test
    fun whatIsHeldAtTheEndIsGivenOutAsItCame() {
        val times = TickTimes()
        times.signals(listOf(raw(start - 10_000, start), raw(start, start)))
        assertEquals(listOf(start, start), times.rest().map { it.at })
    }

    @Test
    fun theClockWrapsEvery2To32Ticks() {
        val times = TickTimes()
        // The clock passes 2³² between the kept message and the live one.
        val base = (1L shl 32) - TickTimes.TICKS_A_SECOND
        val kept = raw(start - 2_000, start, base)
        val live = raw(start + 1_500, base = base)
        assertTrue(kept.tick!! > live.tick!!)
        times.signals(listOf(kept))
        assertEquals(listOf(start - 2_000, start + 1_500), times.signals(listOf(live)).map { it.at })
    }

    @Test
    fun aRestartedModemClockIsTakenAsNewNotAsOld() {
        val times = TickTimes()
        times.signals(listOf(raw(start, start, base = 2_000_000_000), raw(start + 1_500, base = 2_000_000_000)))
        // The modem restarted: its clock starts over, 17 hours behind the one read before.
        val restarted = listOf(raw(start + 60_000, base = 100), raw(start + 60_200, base = 100))
        assertEquals(listOf(start + 60_000, start + 60_200), times.signals(restarted).map { it.at })
        // And is read from now on.
        assertEquals(listOf(start + 50_000), times.signals(listOf(raw(start + 50_000, start + 61_000, base = 100))).map { it.at })
    }

    /** A message [uptime] ms after a modem that started at [boot] began to count. */
    private fun since(boot: Long, uptime: Long, arrived: Long = boot + uptime) =
        QcLogRaw(number++, arrived, 1, 0x6217, byteArrayOf(), uptime * TickTimes.TICKS_A_SECOND / 1000)

    @Test
    fun aRestartAfterHoursIsNotTakenForKeptMessages() {
        val times = TickTimes()
        val boot = start - 3 * 3_600_000L
        times.signals(listOf(since(boot, start - boot), since(boot, start + 1_500 - boot)))
        assertEquals(listOf(start + 20_000), times.signals(listOf(since(boot, start + 20_000 - boot))).map { it.at })
        // Starts again 4 s after its last message and speaks 4.3 s later; then again and again, as in a boot loop.
        for (again in listOf(start + 24_000, start + 42_000, start + 60_000)) {
            val first = listOf(since(again, 4_300), since(again, 4_500, again + 4_600))
            assertEquals(first.map { it.at }, times.signals(first).map { it.at })
            val on = since(again, 14_000)
            assertEquals(listOf(on.at), times.signals(listOf(on)).map { it.at })
        }
        // A kept message is timed by the new count.
        val last = start + 60_000
        times.signals(listOf(since(last, 100_000)))
        assertEquals(listOf(last + 80_000), times.signals(listOf(since(last, 80_000, last + 101_000))).map { it.at })
    }

    @Test
    fun aRestartWithinABatchSplitsIt() {
        val times = TickTimes()
        val boot = start - 3_600_000L
        times.signals(listOf(since(boot, start - boot), since(boot, start + 1_500 - boot)))
        // Before the restart: one on time and one 30 s late. After it: two on time.
        val again = start + 14_000
        val batch = listOf(
            since(boot, start + 10_000 - boot), since(boot, start - 20_000 - boot, start + 10_000),
            since(again, 4_300), since(again, 5_000),
        )
        assertEquals(listOf(start - 20_000, start + 10_000, again + 4_300, again + 5_000), times.signals(batch).map { it.at })
    }

    @Test
    fun aClockReadBeforeTheRestartIsNotGoneBackTo() {
        val times = TickTimes()
        val boot = start - 3_600_000L
        val before = com.efira.app.modem.sec.SdmRaw.clock(start, (start - boot) * TickTimes.TICKS_A_SECOND / 1000)
        // A session begun after the restart: the helper still gives the clock it read before.
        val again = start + 60_000
        val first = listOf(before, since(again, 5_000), since(again, 5_200))
        assertEquals(listOf(start, again + 5_000, again + 5_200), times.signals(first).map { it.at })
        // And gives it once more later.
        val next = listOf(before, since(again, 600_000))
        assertEquals(again + 600_000, times.signals(next).last().at)
        assertEquals(listOf(again + 601_000), times.signals(listOf(since(again, 601_000))).map { it.at })
    }

    @Test
    fun aTornPacketDoesNotSetTheClock() {
        val times = TickTimes()
        val boot = start - 3_600_000L
        times.signals(listOf(since(boot, start - boot), since(boot, start + 1_500 - boot)))
        // An LTE RRC packet of zeros, its time 1.5 h ahead; the helper read its clock from it.
        val ahead = (start + 5_400_000 - boot) * TickTimes.TICKS_A_SECOND / 1000
        val torn = QcLogRaw(number++, start + 2_000, 1, 0x6252, ByteArray(28), ahead)
        val clock = com.efira.app.modem.sec.SdmRaw.clock(start + 2_000, ahead)
        assertEquals(listOf(start + 2_000, start + 2_000), times.signals(listOf(clock, torn)).map { it.at })
        assertEquals(listOf(start + 2_100), times.signals(listOf(since(boot, start + 2_100 - boot))).map { it.at })
        // A whole one counts: channel, direction, length 2, two bytes.
        val whole = QcLogRaw(number++, start + 9_000, 1, 0x6252, byteArrayOf(0, 0, 2, 0, 1, 2), (start + 4_000 - boot) * TickTimes.TICKS_A_SECOND / 1000)
        assertEquals(listOf(start + 4_000), times.signals(listOf(whole)).map { it.at })
    }

    @Test
    fun theHelpersClockTimesTheHandOverAtOnce() {
        val times = TickTimes()
        // The modem's answer at the session's start, read live by the helper: no message.
        val clock = raw(start + 30)
        val reading = com.efira.app.modem.sec.SdmRaw.clock(clock.at, clock.tick!!)
        assertEquals(null, com.efira.app.modem.qc.QcDecode.log(reading))
        // A registration 22 s back, handed over with nothing live after it (flight mode).
        val kept = listOf(raw(start - 23_000, start), raw(start - 22_500, start))
        assertEquals(listOf(start - 23_000, start - 22_500, start + 30), times.signals(listOf(reading) + kept).map { it.at })
    }

    @Test
    fun messagesWithoutATickPassAsTheyCame() {
        val times = TickTimes()
        val plain = QcLogRaw(1, start, 1, 0xB0C0, byteArrayOf())
        assertEquals(listOf(plain), times.signals(listOf(plain)))
    }
}
