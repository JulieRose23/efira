package com.efira.app.modem.qc

import kotlin.math.roundToLong

/*
 * Channel-to-band mapping and values derived from the band, from the 3GPP tables. Shared by every modem the app reads,
 * since a channel number means the same on all of them.
 */

// ── LTE ──────────────────────────────────────────────────────────────────────────────────────────────────────────────

/** A band's downlink channels and the first one's frequency; channels are 100 kHz apart (TS 36.101, table 5.7.3-1). */
private class LteChannels(val band: Int, val first: Int, val last: Int, val firstMhz: Double)

private val LTE_CHANNELS = listOf(
    LteChannels(1, 0, 599, 2110.0), LteChannels(2, 600, 1199, 1930.0), LteChannels(3, 1200, 1949, 1805.0),
    LteChannels(4, 1950, 2399, 2110.0), LteChannels(5, 2400, 2649, 869.0), LteChannels(6, 2650, 2749, 875.0),
    LteChannels(7, 2750, 3449, 2620.0), LteChannels(8, 3450, 3799, 925.0), LteChannels(9, 3800, 4149, 1844.9),
    LteChannels(10, 4150, 4749, 2110.0), LteChannels(11, 4750, 4949, 1475.9), LteChannels(12, 5010, 5179, 729.0),
    LteChannels(13, 5180, 5279, 746.0), LteChannels(14, 5280, 5379, 758.0), LteChannels(17, 5730, 5849, 734.0),
    LteChannels(18, 5850, 5999, 860.0), LteChannels(19, 6000, 6149, 875.0), LteChannels(20, 6150, 6449, 791.0),
    LteChannels(21, 6450, 6599, 1495.9), LteChannels(22, 6600, 7399, 3510.0), LteChannels(23, 7500, 7699, 2180.0),
    LteChannels(24, 7700, 8039, 1525.0), LteChannels(25, 8040, 8689, 1930.0), LteChannels(26, 8690, 9039, 859.0),
    LteChannels(27, 9040, 9209, 852.0), LteChannels(28, 9210, 9659, 758.0), LteChannels(29, 9660, 9769, 717.0),
    LteChannels(30, 9770, 9869, 2350.0), LteChannels(31, 9870, 9919, 462.5), LteChannels(32, 9920, 10359, 1452.0),
    LteChannels(33, 36000, 36199, 1900.0), LteChannels(34, 36200, 36349, 2010.0), LteChannels(35, 36350, 36949, 1850.0),
    LteChannels(36, 36950, 37549, 1930.0), LteChannels(37, 37550, 37749, 1910.0), LteChannels(38, 37750, 38249, 2570.0),
    LteChannels(39, 38250, 38649, 1880.0), LteChannels(40, 38650, 39649, 2300.0), LteChannels(41, 39650, 41589, 2496.0),
    LteChannels(42, 41590, 43589, 3400.0), LteChannels(43, 43590, 45589, 3600.0), LteChannels(44, 45590, 46589, 703.0),
    LteChannels(45, 46590, 46789, 1447.0), LteChannels(46, 46790, 54539, 5150.0), LteChannels(47, 54540, 55239, 5855.0),
    LteChannels(48, 55240, 56739, 3550.0), LteChannels(49, 56740, 58239, 3550.0), LteChannels(50, 58240, 59089, 1432.0),
    LteChannels(51, 59090, 59139, 1427.0), LteChannels(52, 59140, 60139, 3300.0), LteChannels(53, 60140, 60254, 2483.5),
    LteChannels(65, 65536, 66435, 2110.0), LteChannels(66, 66436, 67335, 2110.0), LteChannels(67, 67336, 67535, 738.0),
    LteChannels(68, 67536, 67835, 753.0), LteChannels(69, 67836, 68335, 2570.0), LteChannels(70, 68336, 68585, 1995.0),
    LteChannels(71, 68586, 68935, 617.0), LteChannels(72, 68936, 68985, 461.0), LteChannels(73, 68986, 69035, 460.0),
    LteChannels(74, 69036, 69465, 1475.0), LteChannels(75, 69466, 70315, 1432.0), LteChannels(76, 70316, 70365, 1427.0),
    LteChannels(85, 70366, 70545, 728.0), LteChannels(87, 70546, 70595, 420.0), LteChannels(88, 70596, 70645, 422.0),
    LteChannels(103, 70646, 70655, 757.0), LteChannels(106, 70656, 70705, 935.0),
)

private fun lteChannels(earfcn: Int): LteChannels? = LTE_CHANNELS.firstOrNull { earfcn >= it.first && earfcn <= it.last }

/** The band of a downlink EARFCN; LTE channel numbers never overlap, so a channel identifies its band. */
fun lteBandForEarfcn(earfcn: Int): Int? = lteChannels(earfcn)?.band

/** The centre frequency of a downlink EARFCN, in MHz. */
fun lteDownlinkMhz(earfcn: Int): Double? = lteChannels(earfcn)?.let { it.firstMhz + (earfcn - it.first) / 10.0 }

/** Every LTE band in the table, in numeric order. */
val LTE_BANDS: List<Int> = LTE_CHANNELS.map { it.band }

/**
 * How far below its downlink a paired band's uplink lies, in 0.1 MHz (above when negative); 0 for TDD. Bands missing
 * here have no uplink of their own (29, 32, 67, 69, 75, 76) (TS 36.101, table 5.5-1).
 */
private val LTE_DUPLEX = mapOf(
    1 to 1900, 2 to 800, 3 to 950, 4 to 4000, 5 to 450, 6 to 450, 7 to 1200, 8 to 450, 9 to 950, 10 to 4000, 11 to 480,
    12 to 300, 13 to -310, 14 to -300, 17 to 300, 18 to 450, 19 to 450, 20 to -410, 21 to 480, 22 to 1000, 23 to 1800,
    24 to -1015, 25 to 800, 26 to 450, 27 to 450, 28 to 550, 30 to 450, 31 to 100, 65 to 1900, 66 to 4000, 68 to 550,
    70 to 3000, 71 to -460, 72 to 100, 73 to 100, 74 to 480, 85 to 300, 87 to 100, 88 to 100, 103 to -300, 106 to 390,
) + (33..53).associateWith { 0 }

/** Paired bands' uplink channels (TS 36.101, table 5.7.3-1). */
private val LTE_UPLINK_CHANNELS = mapOf(
    1 to 18000..18599, 2 to 18600..19199, 3 to 19200..19949, 4 to 19950..20399, 5 to 20400..20649,
    6 to 20650..20749, 7 to 20750..21449, 8 to 21450..21799, 9 to 21800..22149, 10 to 22150..22749,
    11 to 22750..22949, 12 to 23010..23179, 13 to 23180..23279, 14 to 23280..23379, 17 to 23730..23849,
    18 to 23850..23999, 19 to 24000..24149, 20 to 24150..24449, 21 to 24450..24599, 22 to 24600..25399,
    23 to 25500..25699, 24 to 25700..26039, 25 to 26040..26689, 26 to 26690..27039, 27 to 27040..27209,
    28 to 27210..27659, 30 to 27660..27759, 31 to 27760..27809, 65 to 131072..131971, 66 to 131972..132671,
    68 to 132672..132971, 70 to 132972..133121, 71 to 133122..133471, 72 to 133472..133521, 73 to 133522..133571,
    74 to 133572..134001, 85 to 134002..134181, 87 to 134182..134231, 88 to 134232..134281, 103 to 134282..134291,
    106 to 134292..134341,
)

/**
 * True when [uplink] is the uplink EARFCN paired with [downlink]: the same channel on a TDD band, the channel the
 * band's duplex spacing pairs with it on a paired one. False for a band without an uplink or one missing here.
 */
fun lteUplinkPairs(downlink: Int, uplink: Int): Boolean {
    val own = lteChannels(downlink) ?: return false
    if (LTE_DUPLEX[own.band] == 0) return uplink == downlink
    val channels = LTE_UPLINK_CHANNELS[own.band] ?: return false
    // Both lists step 100 kHz from the band's lower edges, which lie the duplex spacing apart.
    return uplink == channels.first + (downlink - own.first) && uplink in channels
}

/**
 * The bands a cell on a downlink EARFCN may be camped on as: the channel's own, then every other band holding the same
 * carrier with the same uplink offset (B3 within B9's numbers, B5 as B26, B38 as B41). A network lists those besides
 * its own band (TS 36.331 multiBandInfoList), so a phone locked to one of them is rightly on the cell.
 */
fun lteBandsForEarfcn(earfcn: Int): List<Int> {
    val own = lteChannels(earfcn) ?: return emptyList()
    val duplex = LTE_DUPLEX[own.band] ?: return listOf(own.band)
    // In 0.1 MHz units, where every carrier is an integer.
    val carrier = Math.round(own.firstMhz * 10) + (earfcn - own.first)
    return listOf(own.band) + LTE_CHANNELS.filter { other ->
        val first = Math.round(other.firstMhz * 10)
        other.band != own.band && LTE_DUPLEX[other.band] == duplex && carrier >= first && carrier <= first + (other.last - other.first)
    }.map { it.band }
}

// ── WCDMA and GSM ────────────────────────────────────────────────────────────────────────────────────────────────────

/** Bands' general downlink channels (TS 25.101, table 5.2), without the few additional channels some bands have. */
private val WCDMA_CHANNELS = listOf(
    1 to 10562..10838, 2 to 9662..9938, 3 to 1162..1513, 4 to 1537..1738, 5 to 4357..4458, 7 to 2237..2563, 8 to 2937..3088,
    9 to 9237..9387, 10 to 3112..3388, 11 to 3712..3787, 12 to 3842..3903, 13 to 4017..4043, 14 to 4117..4143,
    19 to 712..763, 20 to 4512..4638, 21 to 862..912, 22 to 4662..5038, 25 to 5112..5413, 26 to 5762..5913,
)

/** The band of a downlink UARFCN; null outside the general channels. Band 6 lies within band 5 and reads as 5. */
fun wcdmaBandForUarfcn(uarfcn: Int): Int? = WCDMA_CHANNELS.firstOrNull { uarfcn in it.second }?.first

/** Offset of each band's general downlink channels: UARFCN = 5 × (MHz − offset) (TS 25.101, table 5.2). */
private val WCDMA_DOWNLINK_OFFSETS = mapOf(
    1 to 0.0, 2 to 0.0, 3 to 1575.0, 4 to 1805.0, 5 to 0.0, 7 to 2175.0, 8 to 340.0, 9 to 0.0, 10 to 1490.0, 11 to 736.0,
    12 to -37.0, 13 to -55.0, 14 to -63.0, 19 to 735.0, 20 to -109.0, 21 to 1326.0, 22 to 2580.0, 25 to 910.0, 26 to -291.0,
)

/**
 * The downlink UARFCN of a 3G carrier at [mhz], from the first band whose general channels hold it; null if none.
 * Overlapping bands number it differently (1 and 4, 2 and 25…); the first one wins.
 */
fun wcdmaUarfcnForMhz(mhz: Double): Int? = WCDMA_CHANNELS.firstNotNullOfOrNull { (band, channels) ->
    WCDMA_DOWNLINK_OFFSETS[band]?.let { Math.round(5 * (mhz - it)).toInt() }?.takeIf { it in channels }
}

/** The downlink frequency of a general downlink UARFCN, MHz; null for other channels. */
fun wcdmaDownlinkMhz(uarfcn: Int): Double? = wcdmaBandForUarfcn(uarfcn)?.let { WCDMA_DOWNLINK_OFFSETS[it] }?.let { it + uarfcn / 5.0 }

/** Offset between each band's general downlink and uplink channel numbers (TS 25.101, tables 5.1 and 5.2). */
private val WCDMA_DUPLEX = mapOf(
    1 to 950, 2 to 400, 3 to 225, 4 to 225, 5 to 225, 7 to 225, 8 to 225, 9 to 475, 10 to 225, 11 to 225, 12 to 225, 13 to 225,
    14 to 225, 19 to 400, 20 to 225, 21 to 400, 22 to 225, 25 to 225, 26 to 225,
)

/** The uplink UARFCN paired with a general downlink one; null for other channels. */
fun wcdmaUplinkForDownlink(downlink: Int): Int? = wcdmaBandForUarfcn(downlink)?.let { WCDMA_DUPLEX[it] }?.let { downlink - it }

/** The downlink UARFCN paired with a general uplink one; null for other channels. */
fun wcdmaDownlinkForUplink(uplink: Int): Int? = WCDMA_CHANNELS.firstNotNullOfOrNull { (band, channels) ->
    WCDMA_DUPLEX[band]?.let { uplink + it }?.takeIf { it in channels }
}

/** Every band whose general downlink channels hold a UARFCN (band 6 alongside band 5, which contains it). */
fun wcdmaBandsForUarfcn(uarfcn: Int): List<Int> =
    WCDMA_CHANNELS.filter { uarfcn in it.second }.map { it.first } + listOfNotNull(6.takeIf { uarfcn in 4387..4413 })

/**
 * The GSM band of an ARFCN: 850, 900 or 1800. Channels 512–810 exist in both 1800 and 1900 MHz and the number alone
 * can't tell which: null.
 */
fun gsmBandForArfcn(arfcn: Int): Int? = when (arfcn) {
    in 128..251 -> 850
    in 0..124, in 955..1023 -> 900
    in 811..885 -> 1800
    else -> null
}

/** The GSM bands an ARFCN may belong to: both 1800 and 1900 for the shared channels. */
fun gsmBandsForArfcn(arfcn: Int): List<Int> = gsmBandForArfcn(arfcn)?.let(::listOf) ?: if (arfcn in 512..810) listOf(1800, 1900) else emptyList()

// ── NR ───────────────────────────────────────────────────────────────────────────────────────────────────────────────

/**
 * An NR band: its downlink channels (TS 38.101-1 table 5.4.2.3-1, 38.101-2 from n257) and its uplink: [duplexMhz]
 * below the downlink (above when negative), 0 for TDD (same channel), or null where unknown here (downlink-only bands
 * and the few paired bands with a different kind of uplink).
 */
private class NrChannels(val band: Int, val first: Long, val last: Long, val duplexMhz: Double?)

/**
 * Ordered for picking a channel's band when several hold it (n78 within n77, n38 and n7 within n41, n5 within n26…):
 * the most used bands first, so 3.5 GHz reads as n78 unless the phone only has n77. The first forty keep their
 * established order; rarer bands follow and only claim channels no other band holds.
 */
private val NR_CHANNELS = listOf(
    NrChannels(1, 422000, 434000, 190.0), NrChannels(3, 361000, 376000, 95.0), NrChannels(28, 151600, 160600, 55.0),
    NrChannels(41, 499200, 537999, 0.0), NrChannels(78, 620000, 653333, 0.0), NrChannels(77, 620000, 680000, 0.0),
    NrChannels(7, 524000, 538000, 120.0), NrChannels(5, 173800, 178800, 45.0), NrChannels(8, 185000, 192000, 45.0),
    NrChannels(20, 158200, 164200, -41.0), NrChannels(38, 514000, 524000, 0.0), NrChannels(40, 460000, 480000, 0.0),
    NrChannels(66, 422000, 440000, 400.0), NrChannels(71, 123400, 130400, -46.0), NrChannels(2, 386000, 398000, 80.0),
    NrChannels(25, 386000, 399000, 80.0), NrChannels(12, 145800, 149200, 30.0), NrChannels(13, 149200, 151200, -31.0),
    NrChannels(14, 151600, 153600, -30.0), NrChannels(18, 172000, 175000, 45.0), NrChannels(26, 171800, 178800, 45.0),
    NrChannels(29, 143400, 145600, null), NrChannels(30, 470000, 472000, 45.0), NrChannels(34, 402000, 405000, 0.0),
    NrChannels(39, 376000, 384000, 0.0), NrChannels(48, 636667, 646666, 0.0), NrChannels(50, 286400, 303400, 0.0),
    NrChannels(51, 285400, 286400, 0.0), NrChannels(53, 496700, 499000, 0.0), NrChannels(65, 422000, 440000, 190.0),
    NrChannels(70, 399000, 404000, 300.0), NrChannels(74, 295000, 303600, 48.0), NrChannels(75, 286400, 303400, null),
    NrChannels(76, 285400, 286400, null), NrChannels(79, 693334, 733333, 0.0),
    NrChannels(257, 2054166, 2104165, 0.0), NrChannels(258, 2016667, 2070832, 0.0), NrChannels(261, 2070833, 2084999, 0.0),
    NrChannels(260, 2229166, 2279165, 0.0), NrChannels(46, 743334, 795000, 0.0),
    // Rarer bands.
    NrChannels(24, 305000, 311800, -101.5), NrChannels(47, 790334, 795000, 0.0), NrChannels(54, 334000, 335000, 0.0),
    NrChannels(67, 147600, 151600, null), NrChannels(72, 92200, 93200, 10.0), NrChannels(85, 145600, 149200, 30.0),
    NrChannels(90, 499200, 538000, 0.0), NrChannels(96, 795000, 875000, 0.0), NrChannels(100, 183880, 185000, 45.0),
    NrChannels(101, 380000, 382000, 0.0), NrChannels(102, 796334, 828333, 0.0), NrChannels(104, 828334, 875000, 0.0),
    NrChannels(105, 122400, 130400, -51.0), NrChannels(106, 187000, 188000, 39.0),
    NrChannels(259, 2270833, 2337499, 0.0), NrChannels(262, 2399166, 2415832, 0.0), NrChannels(263, 2564083, 2794243, 0.0),
)

internal fun nrBandsHolding(arfcn: Long): List<Int> = NR_CHANNELS.filter { arfcn >= it.first && arfcn <= it.last }.map { it.band }

/** Every NR band in the table, by number. */
val NR_BANDS: List<Int> = NR_CHANNELS.map { it.band }.sorted()

/** The same, most used first. */
val NR_BANDS_BY_USE: List<Int> = NR_CHANNELS.map { it.band }

/** Every band whose downlink holds an NR-ARFCN, most used first. */
fun nrBandsForArfcn(arfcn: Long): List<Int> = nrBandsHolding(arfcn)

/**
 * The band of a downlink NR-ARFCN only one band holds; null where several do (n77/n78, n41/n90, n1/n65/n66, n257/n261),
 * since the channel alone does not say which the network uses. For a band shown as a reading; [nrBandForArfcn] picks
 * one where a band must be chosen (a lock, a power class).
 */
fun soleNrBand(arfcn: Long): Int? = nrBandsHolding(arfcn).singleOrNull()

/**
 * The band of a downlink NR-ARFCN: among the bands holding it, those the phone supports ([supported], if known); of
 * several, the one used in [mcc]'s country ([nrBandIn]); else the first (most used).
 */
fun nrBandForArfcn(arfcn: Long, supported: Set<Int> = emptySet(), mcc: Int? = null): Int? {
    val holding = nrBandsHolding(arfcn)
    val usable = holding.filter { it in supported }.ifEmpty { holding }
    if (usable.size > 1 && mcc != null) nrBandIn(usable, mcc)?.let { return it }
    return usable.firstOrNull()
}

/**
 * Picks, among bands that all hold a channel, the one used in [mcc]'s country: mmWave by country first (27.5–28.35 GHz
 * is n261 in North America, within n257, which Japan, Korea and Taiwan use; 26.5–27.5 GHz is n258 in Europe and India,
 * n257 in Japan and Korea), then the first of the region's bands ([BandRegion]: n77 in the US, where Europe has n78 on
 * the same channels). Null if neither decides.
 */
internal fun nrBandIn(bands: List<Int>, mcc: Int): Int? {
    NR_FIRST_IN_COUNTRY[mcc]?.firstOrNull { it in bands }?.let { return it }
    val region = com.efira.app.modem.BandRegion.of(mcc) ?: return null
    val used = region.bands(com.efira.app.modem.BandFamily.NR)
    return bands.firstOrNull { it in used }
}

/**
 * mmWave bands by MCC where the region list can't decide: Japan, Korea and Taiwan licensed only 28 GHz (n257), India
 * 26 GHz (n258), per GSA's mmWave licensing overview.
 */
private val NR_FIRST_IN_COUNTRY: Map<Int, List<Int>> = buildMap {
    for (mcc in listOf(440, 441, 450, 466)) put(mcc, listOf(257))
    for (mcc in listOf(404, 405, 406)) put(mcc, listOf(258))
}

/** False only for a known band whose downlink doesn't hold [arfcn]: a misread band, to be discarded. */
fun nrBandFitsArfcn(band: Int, arfcn: Long): Boolean = NR_CHANNELS.none { it.band == band } || band in nrBandsHolding(arfcn)

/** Nested bands both in wide use, where the channel alone can't identify the band. */
private val NR_TWINS = listOf(Triple(77, 78, 620000L..653333L), Triple(38, 41, 514000L..524000L), Triple(5, 26, 173800L..178800L))

/**
 * A channel's band as a label: "n78", or "n77/78" where two bands hold the channel and the phone's bands
 * ([supported]) don't rule one out. With [pairs] false such a channel gets no label.
 */
fun nrBandLabelForArfcn(arfcn: Long, supported: Set<Int> = emptySet(), pairs: Boolean = true): String? {
    val twins = NR_TWINS.firstOrNull { arfcn in it.third } ?: return nrBandForArfcn(arfcn, supported)?.let { "n$it" }
    val possible = listOf(twins.first, twins.second).filter { supported.isEmpty() || it in supported }
    return when {
        possible.size == 1 -> "n${possible.single()}"
        pairs -> "n${twins.first}/${twins.second}"
        else -> null
    }
}

/** An NR band's duplex mode (TS 38.101-1 table 5.2-1): TDD, FDD, SDL or SUL. */
fun nrDuplex(band: Int): String = when (band) {
    34, 38, 39, 40, 41, 46, 47, 48, 50, 51, 53, 54, 77, 78, 79, 90, 96, 101, 102, 104 -> "TDD"
    75, 76, 109 -> "SDL"
    80, 81, 82, 83, 84, 86, 89, 95, 97, 98, 99 -> "SUL"
    else -> "FDD"
}

/**
 * The uplink NR-ARFCN for [downlink]: the same on a TDD band, the band's default duplex spacing away on a paired one
 * (all below 3 GHz, where the channel raster is 5 kHz). Null for an unknown band or one without its own uplink.
 */
fun nrUplinkArfcn(band: Int, downlink: Long): Long? =
    // Every FR2 band is TDD, including ones missing from this table.
    if (band >= 257) downlink else NR_CHANNELS.firstOrNull { it.band == band }?.duplexMhz?.let { downlink - (it * 200).roundToLong() }

/** FR1 bands whose SSB may use either subcarrier spacing (TS 38.101-1 table 5.4.3.3-1); the others have one. */
private val NR_SSB_EITHER = setOf(5, 34, 38, 39, 41, 66, 90)

/** SSB subcarrier spacings of FR1 bands, kHz (TS 38.101-1 V19.4.0, table 5.4.3.3-1). */
private val NR_SSB_SPACINGS: Map<Int, Set<Int>> =
    listOf(
        1, 2, 3, 7, 8, 12, 13, 14, 18, 20, 25, 26, 28, 29, 30, 31, 51, 54, 65, 67, 68, 70, 71, 72, 74, 75, 76, 85, 87,
        88, 91, 92, 93, 94, 100, 105, 109,
    ).associateWith { setOf(15) } +
        listOf(5, 24, 34, 38, 39, 41, 53, 66, 90, 101).associateWith { setOf(15, 30) } +
        listOf(40, 46, 48, 50, 77, 78, 79, 96, 102, 104).associateWith { setOf(30) }

/**
 * The SSB subcarrier spacings a cell may use, kHz: those of [band], else those of every band holding [arfcn]. A band
 * missing from the table falls back to its frequency range's (FR1 15 and 30, FR2 120 and 240: TS 38.101-1 / -2
 * 5.4.3.3). Empty when neither is known.
 */
fun nrSsbSpacingsKhz(band: Int?, arfcn: Long?): Set<Int> {
    val bands = if (band != null) listOf(band) else arfcn?.let(::nrBandsHolding).orEmpty()
    val fr2 = if (band != null) band >= 257 else arfcn != null && arfcn >= NR_FR2_FIRST_ARFCN
    val rangeWide = if (fr2) setOf(120, 240) else setOf(15, 30)
    if (bands.isEmpty()) return if (arfcn != null) rangeWide else emptySet()
    return bands.flatMap { NR_SSB_SPACINGS[it] ?: rangeWide }.toSet()
}

/** First NR-ARFCN of FR2 (24 250 MHz, TS 38.104 5.4.2.1). */
private const val NR_FR2_FIRST_ARFCN = 2_016_667L

/** FR1 TDD bands that networks run at 30 kHz. */
private val NR_WIDE_SPACING = setOf(38, 40, 41, 46, 48, 77, 78, 79, 90)

/**
 * The SSB subcarrier spacing of a band, which a cell lock must specify: what RRC gave for that SSB ([told]: a
 * measurement object's, SIB4's or a configured cell's ssbSubcarrierSpacing), else by band. Most FR1 bands have one:
 * 30 kHz on the wide TDD bands, 15 kHz elsewhere. Where either is allowed, or the band is unknown, it is the carrier's
 * own ([carrierKhz], if the diagnostics give it), as networks use the same for both. FR2 bands may send the SSB at 120
 * or 240 kHz (TS 38.101-2 table 5.4.3.3-1, Case D and Case E) regardless of the carrier (Verizon's n261 uses 240);
 * without RRC, 120.
 */
fun nrSsbScsKhz(band: Int?, carrierKhz: Int?, told: Int? = null): Int = when {
    told != null -> told
    band != null && band >= 257 -> 120
    carrierKhz != null && (band == null || band in NR_SSB_EITHER && (carrierKhz == 15 || carrierKhz == 30)) -> carrierKhz
    band != null && band in NR_WIDE_SPACING -> 30
    else -> 15
}

/**
 * Maximum resource blocks for a carrier bandwidth (MHz), by subcarrier spacing: TS 38.101-1 table 5.3.2-1 for FR1,
 * 38.101-2 for FR2. 60 kHz appears in both, with different numbers.
 */
private val NR_BLOCKS_FR1 = mapOf(
    15 to mapOf(5 to 25, 10 to 52, 15 to 79, 20 to 106, 25 to 133, 30 to 160, 35 to 188, 40 to 216, 45 to 242, 50 to 270),
    30 to mapOf(
        5 to 11, 10 to 24, 15 to 38, 20 to 51, 25 to 65, 30 to 78, 35 to 92, 40 to 106, 45 to 119, 50 to 133,
        60 to 162, 70 to 189, 80 to 217, 90 to 245, 100 to 273,
    ),
    60 to mapOf(
        10 to 11, 15 to 18, 20 to 24, 25 to 31, 30 to 38, 35 to 44, 40 to 51, 45 to 58, 50 to 65,
        60 to 79, 70 to 93, 80 to 107, 90 to 121, 100 to 135,
    ),
)
private val NR_BLOCKS_FR2 = mapOf(
    60 to mapOf(50 to 66, 100 to 132, 200 to 264),
    120 to mapOf(50 to 32, 100 to 66, 200 to 132, 400 to 264),
)

/** Resource blocks of a carrier in frequency range [fr] (1 or 2); null for a bandwidth the spacing doesn't have. */
fun nrMaxResourceBlocks(fr: Int, scsKhz: Int, bwMhz: Int): Int? = (if (fr == 2) NR_BLOCKS_FR2 else NR_BLOCKS_FR1)[scsKhz]?.get(bwMhz)

/**
 * The bandwidth (MHz) that [blocks] resource blocks need in frequency range [fr]: the narrowest carrier of the spacing
 * with room for them (52 at 15 kHz: 10 MHz). A bandwidth part narrower than its carrier gets the width it would need
 * as a carrier.
 */
fun nrWidthMhz(fr: Int, scsKhz: Int, blocks: Int): Int? =
    (if (fr == 2) NR_BLOCKS_FR2 else NR_BLOCKS_FR1)[scsKhz]?.entries?.sortedBy { it.key }?.firstOrNull { it.value >= blocks }?.key

// ── CDMA2000 (3GPP2 C.S0057) ────────────────────────────────────────────────────────────────────────────────────────

/** Common CDMA2000 Band Classes (BC0..BC15). */
val CDMA_BANDS: List<Int> = listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)

/** Downlink carrier centre frequency (MHz) for CDMA2000 [bandClass] and RF [channel]; null if unknown or out of range. */
fun cdmaDownlinkMhz(bandClass: Int, channel: Int): Double? = when (bandClass) {
    0 -> when (channel) {
        in 1..799 -> 870.0 + 0.03 * channel
        in 991..1023 -> 870.0 + 0.03 * (channel - 1023)
        else -> null
    }
    1 -> if (channel in 0..1199) 1930.0 + 0.05 * channel else null
    3 -> when (channel) {
        in 1..799 -> 860.0 + 0.0125 * channel
        in 801..1039 -> 843.0 + 0.0125 * (channel - 800)
        else -> null
    }
    4 -> if (channel in 0..599) 1840.0 + 0.05 * channel else null
    5 -> when (channel) {
        in 1..300 -> 462.5 + 0.025 * channel
        in 401..472 -> 460.0 + 0.025 * (channel - 400)
        else -> null
    }
    6 -> if (channel in 0..1199) 2110.0 + 0.05 * channel else null
    7 -> if (channel in 0..359) 746.0 + 0.05 * channel else null
    10 -> when (channel) {
        in 0..719 -> 851.0 + 0.025 * channel
        in 720..919 -> 896.0 + 0.025 * (channel - 720)
        else -> null
    }
    14 -> if (channel in 0..1299) 1930.0 + 0.05 * channel else null
    15 -> if (channel in 0..899) 2110.0 + 0.05 * channel else null
    else -> null
}

/** Short spectrum label for a CDMA2000 Band Class ("800 MHz", "1900 MHz PCS", etc.). */
fun cdmaBandFrequency(bandClass: Int): String? = when (bandClass) {
    0 -> "850 MHz"
    1, 14 -> "1900 MHz"
    3 -> "800 MHz"
    4 -> "1750 MHz"
    5 -> "450 MHz"
    6 -> "2100 MHz"
    7 -> "700 MHz"
    10 -> "800 MHz"
    15 -> "1700 MHz"
    else -> null
}
