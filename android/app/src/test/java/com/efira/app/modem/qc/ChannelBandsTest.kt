package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Channel numbers to bands and frequencies, checked against the 3GPP tables. */
class ChannelBandsTest {
    @Test
    fun lteChannelsNameTheirBand() {
        assertEquals(1, lteBandForEarfcn(0))
        assertEquals(3, lteBandForEarfcn(1500))
        assertEquals(7, lteBandForEarfcn(3025))
        assertEquals(20, lteBandForEarfcn(6300))
        assertEquals(28, lteBandForEarfcn(9360))
        assertEquals(38, lteBandForEarfcn(38000))
        assertEquals(66, lteBandForEarfcn(66786))
        assertEquals(71, lteBandForEarfcn(68661))
        assertEquals(106, lteBandForEarfcn(70700))
        // Between band 14 and band 17, and past the last band.
        assertNull(lteBandForEarfcn(5500))
        assertNull(lteBandForEarfcn(80000))
        assertNull(lteBandForEarfcn(-1))
    }

    @Test
    fun uplinkEarfcnPairsOnlyWithItsDownlink() {
        // TS 36.101 table 5.7.3-1: each paired band's uplink list starts where its downlink's does.
        assertTrue(lteUplinkPairs(0, 18_000))
        assertTrue(lteUplinkPairs(1275, 19_275))
        assertTrue(lteUplinkPairs(3599, 21_599))
        assertTrue(lteUplinkPairs(9659, 27_659))
        assertTrue(lteUplinkPairs(65_536, 131_072))
        assertTrue(lteUplinkPairs(67_036, 132_572))
        assertTrue(lteUplinkPairs(68_661, 133_197))
        assertTrue(lteUplinkPairs(70_700, 134_336))
        // B66 and B70 have more downlink than uplink channels: the top ones pair with none.
        assertFalse(lteUplinkPairs(67_200, 132_736))
        assertFalse(lteUplinkPairs(68_500, 133_136))
        // TDD: the same channel; a band without an uplink (B29, B32): none.
        assertTrue(lteUplinkPairs(39_348, 39_348))
        assertFalse(lteUplinkPairs(39_348, 3934))
        assertFalse(lteUplinkPairs(9_700, 27_700))
        assertFalse(lteUplinkPairs(10_000, 28_000))
        // A cut uplink, or another band's.
        assertFalse(lteUplinkPairs(67_036, 1325))
        assertFalse(lteUplinkPairs(100, 18_101))
        assertFalse(lteUplinkPairs(5_500, 23_500))
    }

    @Test
    fun ssbSpacingsByBandOrByTheBandsHoldingTheChannel() {
        assertEquals(setOf(15), nrSsbSpacingsKhz(3, null))
        assertEquals(setOf(30), nrSsbSpacingsKhz(78, null))
        assertEquals(setOf(15, 30), nrSsbSpacingsKhz(41, null))
        assertEquals(setOf(30), nrSsbSpacingsKhz(null, 641_760L))
        assertEquals(setOf(15), nrSsbSpacingsKhz(null, 372_750L))
        assertEquals(setOf(120, 240), nrSsbSpacingsKhz(261, null))
        assertEquals(setOf(120, 240), nrSsbSpacingsKhz(null, 2_071_387L))
        // A band missing from the table: its range's.
        assertEquals(setOf(15, 30), nrSsbSpacingsKhz(255, null))
        assertEquals(emptySet<Int>(), nrSsbSpacingsKhz(null, null))
    }

    @Test
    fun aCarrierIsInEveryBandThatHoldsItTheSameWay() {
        // 850 MHz: B5's carriers are also B26's, and B18's, B6's and B19's where they overlap (all 45 MHz duplex).
        assertEquals(listOf(5, 18, 26), lteBandsForEarfcn(2400))
        assertEquals(listOf(5, 6, 19, 26), lteBandsForEarfcn(2500))
        assertEquals(listOf(5, 26), lteBandsForEarfcn(2620))
        assertEquals(listOf(2, 25), lteBandsForEarfcn(900))
        assertEquals(listOf(4, 10, 66), lteBandsForEarfcn(2000))
        assertEquals(listOf(38, 41), lteBandsForEarfcn(38000))
        assertEquals(listOf(12, 17, 85), lteBandsForEarfcn(5100))
        // B3 and B7 share their carriers with no other band; B1's are B65's too.
        assertEquals(listOf(3), lteBandsForEarfcn(1300))
        assertEquals(listOf(7), lteBandsForEarfcn(3050))
        assertEquals(listOf(1, 65), lteBandsForEarfcn(300))
        // B28 and B20 overlap in frequency but with opposite duplex direction: not the same carrier.
        assertEquals(listOf(20), lteBandsForEarfcn(6300))
        assertEquals(emptyList<Int>(), lteBandsForEarfcn(5500))
        assertEquals(listOf(78, 77, 48), nrBandsForArfcn(643296))
        assertEquals(listOf(5, 6), wcdmaBandsForUarfcn(4400))
        assertEquals(listOf(1800, 1900), gsmBandsForArfcn(600))
        assertEquals(listOf(900), gsmBandsForArfcn(50))
        assertTrue(LTE_BANDS.containsAll(listOf(1, 3, 7, 20, 66, 71, 106)) && NR_BANDS.containsAll(listOf(1, 78, 257)))
        assertEquals(78, NR_BANDS_BY_USE[4])
    }

    @Test
    fun lteFrequencies() {
        assertEquals(1835.0, lteDownlinkMhz(1500)!!, 1e-9)
        assertEquals(2647.5, lteDownlinkMhz(3025)!!, 1e-9)
        assertEquals(806.0, lteDownlinkMhz(6300)!!, 1e-9)
        assertEquals(2145.0, lteDownlinkMhz(66786)!!, 1e-9)
        assertNull(lteDownlinkMhz(5500))
    }

    @Test
    fun everyLteBandFollowsTheOneBefore() {
        // In the standard's table no two bands share a channel: every channel of a band maps to that band only.
        for (band in listOf(1, 2, 3, 4, 5, 7, 8, 12, 13, 20, 25, 26, 28, 32, 38, 40, 41, 42, 43, 46, 48, 66, 71, 85)) {
            val channels = (0..71000).filter { lteBandForEarfcn(it) == band }
            assertTrue("band $band", channels.isNotEmpty() && channels.last() - channels.first() == channels.size - 1)
        }
    }

    @Test
    fun wcdmaAndGsm() {
        assertEquals(1, wcdmaBandForUarfcn(10687))
        assertEquals(8, wcdmaBandForUarfcn(3011))
        assertEquals(5, wcdmaBandForUarfcn(4400))
        assertEquals(20, wcdmaBandForUarfcn(4550))
        assertNull(wcdmaBandForUarfcn(5000 + 10000))
        // Downlink frequency to UARFCN: band 1, band 8, band 4 (its own offset).
        assertEquals(10564, wcdmaUarfcnForMhz(2112.8))
        assertEquals(3012, wcdmaUarfcnForMhz(942.4))
        assertEquals(2237, wcdmaUarfcnForMhz(2622.4))
        assertNull(wcdmaUarfcnForMhz(1000.0))
        // Bands 1 and 4 share their downlink; the frequency alone gives band 1's number.
        assertEquals(10562, wcdmaUarfcnForMhz(2112.4))
        assertEquals(2112.4, wcdmaDownlinkMhz(1537)!!, 1e-9)
        assertEquals(942.4, wcdmaDownlinkMhz(3012)!!, 1e-9)
        // An uplink channel's downlink: band 1 (9787 in a call), band 8, band 2, off-band.
        assertEquals(10737, wcdmaDownlinkForUplink(9787))
        assertEquals(3012, wcdmaDownlinkForUplink(2787))
        assertEquals(9800, wcdmaDownlinkForUplink(9400))
        assertNull(wcdmaDownlinkForUplink(20000))
        // Every general channel's frequency maps back to a channel on that frequency.
        for (uarfcn in 0..16383) {
            val mhz = wcdmaDownlinkMhz(uarfcn) ?: continue
            assertEquals("$uarfcn", mhz, wcdmaDownlinkMhz(wcdmaUarfcnForMhz(mhz)!!)!!, 1e-9)
        }

        assertEquals(900, gsmBandForArfcn(37))
        assertEquals(900, gsmBandForArfcn(1000))
        assertEquals(900, gsmBandForArfcn(960))
        assertEquals(850, gsmBandForArfcn(190))
        assertEquals(1800, gsmBandForArfcn(850))
        // 1800 and 1900 MHz number these the same.
        assertNull(gsmBandForArfcn(600))
        assertNull(gsmBandForArfcn(300))
    }

    @Test
    fun nrChannelsAndThePhonesBands() {
        assertEquals(1, nrBandForArfcn(431_000))
        assertEquals(3, nrBandForArfcn(371_570))
        assertEquals(28, nrBandForArfcn(155_050))
        assertEquals(78, nrBandForArfcn(636_000))
        assertEquals(77, nrBandForArfcn(660_000))
        assertEquals(41, nrBandForArfcn(520_000))
        assertEquals(257, nrBandForArfcn(2_079_167))
        assertNull(nrBandForArfcn(50_000))
        // Of the bands holding a channel, the phone's.
        assertEquals(77, nrBandForArfcn(636_000, setOf(1, 3, 77)))
        assertEquals(48, nrBandForArfcn(640_000, setOf(48)))
        assertEquals(7, nrBandForArfcn(530_000, setOf(1, 3, 7, 28, 78)))
        assertEquals(78, nrBandForArfcn(636_000, setOf(1, 3)))
        // Bands only in the table's later part.
        assertEquals(24, nrBandForArfcn(306_000))
        assertEquals(96, nrBandForArfcn(800_000))
    }

    @Test
    fun aChannelOnlyOneBandHolds() {
        assertEquals(40, soleNrBand(466_090))
        assertEquals(28, soleNrBand(156_510))
        assertEquals(3, soleNrBand(372_750))
        // Shared: n1/n65/n66, n77/n78, n257/n261, n5 inside n26.
        assertNull(soleNrBand(431_070))
        assertNull(soleNrBand(645_024))
        assertNull(soleNrBand(2_074_267))
        assertNull(soleNrBand(176_910))
        assertNull(soleNrBand(50_000))
    }

    @Test
    fun aBandThatCannotHoldTheChannel() {
        assertTrue(nrBandFitsArfcn(78, 636_000))
        assertTrue(nrBandFitsArfcn(77, 636_000))
        assertFalse(nrBandFitsArfcn(1, 636_000))
        // A band missing from the table gets the benefit of the doubt.
        assertTrue(nrBandFitsArfcn(999, 636_000))
    }

    @Test
    fun labelsWhereTwoBandsHoldAChannel() {
        assertEquals("n77/78", nrBandLabelForArfcn(636_000))
        assertEquals("n78", nrBandLabelForArfcn(636_000, setOf(1, 78)))
        assertEquals("n77", nrBandLabelForArfcn(636_000, setOf(1, 77)))
        assertEquals("n77/78", nrBandLabelForArfcn(636_000, setOf(77, 78)))
        assertNull(nrBandLabelForArfcn(636_000, pairs = false))
        assertEquals("n38/41", nrBandLabelForArfcn(520_000))
        assertEquals("n5/26", nrBandLabelForArfcn(175_000))
        assertEquals("n77", nrBandLabelForArfcn(660_000))
        assertEquals("n1", nrBandLabelForArfcn(431_000))
        assertNull(nrBandLabelForArfcn(50_000))
    }

    @Test
    fun theUplinkOfANrCarrier() {
        assertEquals(352_570L, nrUplinkArfcn(3, 371_570))
        assertEquals(393_000L, nrUplinkArfcn(1, 431_000))
        assertEquals(166_400L, nrUplinkArfcn(20, 158_200))
        assertEquals(628_800L, nrUplinkArfcn(78, 628_800))
        assertEquals(2_079_167L, nrUplinkArfcn(257, 2_079_167))
        assertEquals(2_500_000L, nrUplinkArfcn(300, 2_500_000))
        // Downlink only, and a band that doesn't exist.
        assertNull(nrUplinkArfcn(75, 290_000))
        assertNull(nrUplinkArfcn(99, 290_000))
    }

    @Test
    fun theSpacingOfABandsSsb() {
        assertEquals(15, nrSsbScsKhz(1, 30))
        assertEquals(15, nrSsbScsKhz(1, null))
        assertEquals(30, nrSsbScsKhz(78, 15))
        assertEquals(120, nrSsbScsKhz(257, null))
        // Either spacing: the carrier's own, if it is one of the two.
        assertEquals(15, nrSsbScsKhz(41, 15))
        assertEquals(30, nrSsbScsKhz(41, 30))
        assertEquals(30, nrSsbScsKhz(41, 60))
        // Every FR2 band sends its SSB at 120 or 240 kHz (38.101-2 table 5.4.3.3-1): RRC's value, else 120.
        assertEquals(240, nrSsbScsKhz(261, 120, told = 240))
        assertEquals(120, nrSsbScsKhz(261, 120))
        assertEquals(120, nrSsbScsKhz(257, 60))
        assertEquals(30, nrSsbScsKhz(5, 15, told = 30))
        assertEquals(15, nrSsbScsKhz(66, null))
        // No band known: the carrier's, else 15 kHz.
        assertEquals(60, nrSsbScsKhz(null, 60))
        assertEquals(15, nrSsbScsKhz(null, null))
    }

    @Test
    fun resourceBlocksOfACarrier() {
        assertEquals(106, nrMaxResourceBlocks(1, 15, 20))
        assertEquals(273, nrMaxResourceBlocks(1, 30, 100))
        assertEquals(217, nrMaxResourceBlocks(1, 30, 80))
        assertEquals(135, nrMaxResourceBlocks(1, 60, 100))
        assertEquals(132, nrMaxResourceBlocks(2, 60, 100))
        assertEquals(264, nrMaxResourceBlocks(2, 120, 400))
        assertNull(nrMaxResourceBlocks(1, 15, 100))
        assertNull(nrMaxResourceBlocks(2, 30, 100))
    }

    /**
     * Where two bands hold a channel, the country decides: 28 GHz is n261 in the US (Verizon), n257 in Japan, Korea
     * and Taiwan; 26.5–27.5 GHz is n258 in Europe and India, n257 in Japan; 3.3–3.8 GHz is n77 in the US, n78 in
     * Europe. Without a country, or with one that doesn't decide, the most common band.
     */
    @Test
    fun aChannelOfTwoBandsGoesByTheCountry() {
        assertEquals(257, nrBandForArfcn(2_074_267))
        assertEquals(261, nrBandForArfcn(2_074_267, mcc = 311))
        assertEquals(257, nrBandForArfcn(2_074_267, mcc = 440))
        assertEquals(257, nrBandForArfcn(2_074_267, mcc = 450))
        assertEquals(258, nrBandForArfcn(2_060_000, mcc = 262))
        assertEquals(258, nrBandForArfcn(2_060_000, mcc = 405))
        assertEquals(257, nrBandForArfcn(2_060_000, mcc = 441))
        assertEquals(77, nrBandForArfcn(640_000, mcc = 310))
        assertEquals(78, nrBandForArfcn(640_000, mcc = 262))
        // The phone's bands first: a phone with only n257 at 28 GHz.
        assertEquals(257, nrBandForArfcn(2_074_267, setOf(257), mcc = 311))
        // A country whose region has neither: the most common.
        assertEquals(257, nrBandForArfcn(2_074_267, mcc = 602))
        assertEquals(null, nrBandIn(listOf(257, 261), 602))
    }
}
