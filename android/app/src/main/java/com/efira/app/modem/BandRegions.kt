package com.efira.app.modem

/**
 * Regions by mobile country code, with the bands in commercial use across each (3GPP numbers; GSM by MHz). Used to
 * order band choices; not every band some country in the region has licensed.
 */
enum class BandRegion {
    EUROPE, NORTH_AMERICA, LATIN_AMERICA, MIDDLE_EAST, ASIA, OCEANIA, AFRICA;

    /** The region's bands of [family]; NR SA and NSA share one list. */
    fun bands(family: BandFamily): Set<Int> = when (family) {
        BandFamily.LTE -> LTE.getValue(this)
        BandFamily.NR, BandFamily.NR_SA, BandFamily.NR_NSA -> NR.getValue(this)
        BandFamily.WCDMA -> WCDMA.getValue(this)
        BandFamily.GSM -> GSM.getValue(this)
        BandFamily.CDMA -> CDMA.getValue(this)
    }

    companion object {
        /** Region of an MCC (ITU-T E.212 zones; the Middle East split out of zone 4). */
        fun of(mcc: Int): BandRegion? = when (mcc) {
            in 200..299 -> EUROPE
            in 300..330 -> NORTH_AMERICA // 330: Puerto Rico, on the US bands
            in 331..399 -> LATIN_AMERICA
            in 415..427, in 430..432 -> MIDDLE_EAST
            in 400..499 -> ASIA
            505, in 530..549 -> OCEANIA
            in 500..599 -> ASIA
            in 600..699 -> AFRICA
            in 700..799 -> LATIN_AMERICA
            else -> null
        }

        private val LTE = mapOf(
            EUROPE to setOf(1, 3, 7, 8, 20, 28, 32, 38, 40),
            NORTH_AMERICA to setOf(2, 4, 5, 7, 12, 13, 14, 17, 25, 26, 29, 30, 41, 46, 48, 66, 71),
            LATIN_AMERICA to setOf(1, 2, 3, 4, 5, 7, 8, 12, 17, 28, 38, 40, 41, 66),
            MIDDLE_EAST to setOf(1, 3, 7, 8, 20, 28, 38, 40, 41, 42),
            ASIA to setOf(1, 3, 5, 7, 8, 11, 18, 19, 20, 21, 26, 28, 34, 38, 39, 40, 41, 42),
            OCEANIA to setOf(1, 3, 5, 7, 8, 28, 40, 42),
            AFRICA to setOf(1, 3, 7, 8, 20, 28, 38, 40, 41),
        )
        private val NR = mapOf(
            EUROPE to setOf(1, 3, 7, 8, 20, 28, 38, 75, 78, 258),
            NORTH_AMERICA to setOf(2, 5, 25, 41, 48, 66, 70, 71, 77, 258, 260, 261),
            LATIN_AMERICA to setOf(2, 3, 5, 7, 28, 66, 71, 78),
            MIDDLE_EAST to setOf(1, 3, 7, 8, 28, 40, 41, 77, 78, 258),
            ASIA to setOf(1, 3, 5, 8, 28, 40, 41, 77, 78, 79, 257, 258),
            OCEANIA to setOf(1, 3, 5, 7, 8, 28, 40, 78, 258),
            AFRICA to setOf(1, 3, 7, 8, 28, 38, 40, 41, 78),
        )
        private val WCDMA = mapOf(
            EUROPE to setOf(1, 8),
            NORTH_AMERICA to setOf(2, 4, 5),
            LATIN_AMERICA to setOf(1, 2, 4, 5, 8),
            MIDDLE_EAST to setOf(1, 8),
            ASIA to setOf(1, 5, 6, 8, 19),
            OCEANIA to setOf(1, 5, 8),
            AFRICA to setOf(1, 8),
        )
        private val GSM = mapOf(
            EUROPE to setOf(900, 1800),
            NORTH_AMERICA to setOf(850, 1900),
            LATIN_AMERICA to setOf(850, 900, 1800, 1900),
            MIDDLE_EAST to setOf(900, 1800),
            ASIA to setOf(900, 1800),
            OCEANIA to setOf(900, 1800),
            AFRICA to setOf(900, 1800),
        )
        private val CDMA = mapOf(
            EUROPE to setOf(0, 5),
            NORTH_AMERICA to setOf(0, 1, 10, 15),
            LATIN_AMERICA to setOf(0, 1),
            MIDDLE_EAST to setOf(0, 1),
            ASIA to setOf(0, 3, 6),
            OCEANIA to setOf(0),
            AFRICA to setOf(0, 5),
        )
    }
}

/** A family's bands split into [main] (relevant here, listed first) and [rest] (folded). */
data class BandGroups(val main: List<Int>, val rest: List<Int>) {
    companion object {
        /** With fewer leftover bands than this, everything stays in one list. */
        private const val FOLD_MIN = 3

        /**
         * Splits [all] (the modem's list) into region, [seen] and [held] bands versus the rest. Returns one list when
         * none match or nearly all do. A lock of [most] bands adds none: listed, it would be nearly the whole list.
         */
        fun of(family: BandFamily, all: Set<Int>, region: BandRegion, seen: Set<Int> = emptySet(), held: Set<Int> = emptySet()): BandGroups {
            val wanted = region.bands(family)
            val pinned = if (most(held, all)) emptySet() else held
            val main = all.filter { it in wanted || it in seen || it in pinned }.sorted()
            val rest = (all - main.toSet()).sorted()
            if (main.isEmpty() || rest.size < FOLD_MIN) return BandGroups(all.sorted(), emptyList())
            return BandGroups(main, rest)
        }

        /** Whether [held] keeps more than half of [all]: such a lock reads as "all except" the others. */
        fun most(held: Set<Int>, all: Set<Int>): Boolean = held.size * 2 > all.size
    }
}
