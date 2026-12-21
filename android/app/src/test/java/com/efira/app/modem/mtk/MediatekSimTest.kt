package com.efira.app.modem.mtk

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `+CRSM` as a Helio A22's modem answers it, the values made up. */
class MediatekSimTest {
    @Test
    fun answersAreTheResponseThenItsStatus() {
        assertArrayEquals(byteArrayOf(0x62, 0x1C, 0x90.toByte(), 0x00), MediatekSim.answer("+CRSM: 144, 0, \"621C\""))
        // A file the card does not have: the status alone (6A 82).
        assertArrayEquals(byteArrayOf(0x6A, 0x82.toByte()), MediatekSim.answer("+CRSM: 106,130"))
        assertNull(MediatekSim.answer("OK"))
    }

    @Test
    fun getResponseAsksForTheWholeDescription() {
        val sent = ArrayList<String>()
        val card = MediatekSim { line -> sent += line; "+CRSM: 144,0,\"6219\"" }
        card.send(0x6F7E, 192, 0, 0, 15, "3F007FFF")
        card.send(0x6F7E, 176, 0, 0, 11, "3F007FFF")
        assertEquals(listOf("AT+CRSM=192,28542,0,0,0,,\"3F007FFF\"", "AT+CRSM=176,28542,0,0,11,,\"3F007FFF\""), sent)
    }

    @Test
    fun theOtherCardIsReadOnTheSecondStackThenTheChannelTurnsBack() {
        val sent = ArrayList<Pair<String, Int>>()
        var homes = 0
        // A card with EF.ICCID alone: a transparent file of 10 bytes (FCP 82 41, 80 000A).
        val card = MediatekSource.otherCard({ line, stack ->
            sent += line to stack
            when {
                line == "AT" -> ""
                line.startsWith("AT+CRSM=192,12258,") -> "+CRSM: 144,0,\"620C8202412183022FE28002000A\""
                line.startsWith("AT+CRSM=176,12258,0,0,10,") -> "+CRSM: 144,0,\"98942000001234567890\""
                else -> "+CRSM: 106,130"
            }
        }) { homes++ }
        assertEquals("89490200002143658709", card?.iccid)
        assertEquals("AT" to 1, sent.first())
        assertTrue(sent.all { it.second == 1 })
        assertEquals(1, homes)
    }

    @Test
    fun aChannelForOneSimFailsAtOnceAndIsStillTurnedBack() {
        val sent = ArrayList<String>()
        var homes = 0
        val failure = runCatching {
            MediatekSource.otherCard({ line, stack ->
                sent += line
                if (stack == 1) throw IOException("/dev/socket/rild-atci speaks for one SIM only") else ""
            }) { homes++ }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("/dev/socket/rild-atci speaks for one SIM only", failure?.message)
        assertEquals(listOf("AT"), sent)
        assertEquals(1, homes)
    }
}
