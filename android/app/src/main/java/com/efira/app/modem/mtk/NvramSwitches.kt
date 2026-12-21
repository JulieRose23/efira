package com.efira.app.modem.mtk

import androidx.annotation.StringRes
import com.efira.app.R

/**
 * Known fields among the modem's own settings (SBP), each found by its name in the modem's database and shown as one
 * switch, choice or count rather than a bit among thousands. Only what the phone reports to the network or uses; never a
 * field [NvramGuard] keeps. Names and value names as a Dimensity 8500 (MT6899) database has them; a database that lacks
 * a field shows no switch for it.
 */
object NvramSwitches {
    enum class Group(@StringRes val title: Int, @StringRes val note: Int = 0) {
        UPLINK(R.string.nvram_sw_uplink),
        DOWNLINK(R.string.nvram_sw_downlink),
        RELEASE(R.string.nvram_sw_release),
        POWER(R.string.nvram_sw_power),
        CALLS(R.string.nvram_sw_calls),
        SRS(R.string.nvram_sw_srs, R.string.nvram_sw_srs_note),
    }

    sealed interface Kind {
        /** On or off: the field holds [on] while the feature works, [off] while it does not. */
        class Toggle(val on: Long, val off: Long) : Kind

        /**
         * One of [values] (the database's named ones when null), named by [names] where given, else as the database names
         * them, or as numbers where [numbers].
         */
        class Choice(val values: List<Long>? = null, val names: Map<Long, Int> = emptyMap(), val numbers: Boolean = false) : Kind

        /** Bits switched one by one, each named. */
        class Flags(val names: List<Pair<Long, Int>>) : Kind

        /** A count from [range]. */
        class Count(val range: LongRange) : Kind
    }

    /** A known field: [title] and [about] in the app's words, or [name] where its name is the same in every language. */
    class Switch(
        val field: String,
        val group: Group,
        val kind: Kind,
        @StringRes val title: Int = 0,
        @StringRes val about: Int = 0,
        val name: String? = null,
    )

    private val onIsZero = Kind.Toggle(on = 0, off = 1)
    private val onIsOne = Kind.Toggle(on = 1, off = 0)

    /** Bandwidth parts per band: 255 is the database's "invalid", left to the phone. */
    private val bandwidthParts = Kind.Choice(listOf(2, 4, 255), mapOf(255L to R.string.nvram_sw_not_set), numbers = true)

    private fun srs(band: String, mode: String) = Switch("SBP_SRS_AS_CAP_${band}_$mode", Group.SRS, Kind.Choice(), name = "${band.lowercase()} $mode")

    val all: List<Switch> = listOf(
        Switch("SBP_DISABLE_UL_256QAM", Group.UPLINK, onIsZero, R.string.nvram_sw_ul256, R.string.nvram_sw_ul256_about),
        Switch("SBP_NR_SA_TX_DOWNGRADE", Group.UPLINK, onIsOne, R.string.nvram_sw_sa_tx, R.string.nvram_sw_sa_tx_about),
        // 1 TDD+FDD, 2 FDD+FDD, 4 TDD+TDD: the database names every sum of them.
        Switch(
            "SBP_NL1_ENABLE_NR_UL_CA_TYPE", Group.UPLINK,
            Kind.Flags(listOf(1L to R.string.nvram_sw_tdd_fdd, 2L to R.string.nvram_sw_fdd_fdd, 4L to R.string.nvram_sw_tdd_tdd)),
            R.string.nvram_sw_ul_ca, R.string.nvram_sw_ul_ca_about,
        ),
        Switch("SBP_NL1_ENABLE_NR_UL_INTRA_CCA", Group.UPLINK, onIsOne, R.string.nvram_sw_ul_intra, R.string.nvram_sw_ul_intra_about),
        Switch(
            "SBP_CONFIG_INTER_INTRA_UL_CA_DISABLE", Group.UPLINK,
            Kind.Choice(
                listOf(255, 1, 2, 3),
                mapOf(255L to R.string.nvram_sw_not_used, 1L to R.string.nvram_sw_within_band, 2L to R.string.nvram_sw_between_bands, 3L to R.string.nvram_sw_all),
            ),
            R.string.nvram_sw_ul_ca_off, R.string.nvram_sw_ul_ca_off_about,
        ),
        Switch("SBP_NR_CA_MAX_UL_CC_NUM", Group.UPLINK, Kind.Count(1L..4L), R.string.nvram_sw_ul_cc, R.string.nvram_sw_ul_cc_about),
        Switch("SBP_DISABLE_R17_ULTXSW_CAP_REPORT", Group.UPLINK, onIsZero, R.string.nvram_sw_ul_txsw, R.string.nvram_sw_ul_txsw_about),

        Switch("SBP_NR_CA_MAX_CC_NUM", Group.DOWNLINK, Kind.Count(1L..8L), R.string.nvram_sw_nr_cc, R.string.nvram_sw_nr_cc_about),
        Switch("SBP_NR_CA_MAX_CC_FR1_NUM", Group.DOWNLINK, Kind.Count(1L..8L), R.string.nvram_sw_fr1_cc, R.string.nvram_sw_fr1_cc_about),
        Switch(
            "SBP_SET_LTE_DL_CC_NUMBER_LIMIT", Group.DOWNLINK, Kind.Choice(listOf(2, 3, 4, 5, 255), mapOf(255L to R.string.nvram_sw_no_limit), numbers = true),
            R.string.nvram_sw_lte_cc, R.string.nvram_sw_lte_cc_about,
        ),
        Switch("SBP_NR_SA_RX_DOWNGRADE", Group.DOWNLINK, onIsOne, R.string.nvram_sw_sa_rx, R.string.nvram_sw_sa_rx_about),
        // 1 FDD, 2 TDD, 3 both.
        Switch(
            "SBP_NL1_FR1FDD_FR1TDD_CA_SPCELL", Group.DOWNLINK, Kind.Flags(listOf(1L to R.string.nvram_sw_fdd, 2L to R.string.nvram_sw_tdd)),
            R.string.nvram_sw_spcell, R.string.nvram_sw_spcell_about,
        ),
        Switch("SBP_NR_REL16_DIRECT_SCELL_ACT", Group.DOWNLINK, onIsOne, R.string.nvram_sw_direct_scell, R.string.nvram_sw_direct_scell_about),
        Switch("SBP_NR_UE_CAP_AGGBW_BCS5", Group.DOWNLINK, onIsOne, R.string.nvram_sw_bcs5, R.string.nvram_sw_bcs5_about),
        Switch("SBP_NR_BWP_SAME_NUMEROLOGY_FDD", Group.DOWNLINK, bandwidthParts, R.string.nvram_sw_bwp_fdd, R.string.nvram_sw_bwp_about),
        Switch("SBP_NR_BWP_SAME_NUMEROLOGY_TDD", Group.DOWNLINK, bandwidthParts, R.string.nvram_sw_bwp_tdd, R.string.nvram_sw_bwp_about),

        Switch("SBP_ENABLE_R17_SPECIFIC_IE_REPORT", Group.RELEASE, onIsOne, R.string.nvram_sw_r17_under_r16, R.string.nvram_sw_r17_under_r16_about),
        // 0 is "Enable" the restriction.
        Switch("SBP_NR_CAP_ENABLE_AS_REL_R17_RESTRICTION", Group.RELEASE, onIsZero, R.string.nvram_sw_r17_hold, R.string.nvram_sw_r17_hold_about),
        // 1 reports RRC Inactive as unsupported.
        Switch("SBP_DISABLE_NR_RRC_INACTIVE_STATUS", Group.RELEASE, onIsZero, R.string.nvram_sw_inactive, R.string.nvram_sw_inactive_about),
        Switch("SBP_ENHANCED_SKIP_UPLINK_TX_DYNAMIC", Group.RELEASE, onIsOne, R.string.nvram_sw_skip_ul, R.string.nvram_sw_skip_ul_about),
        Switch("SBP_NR_R17_PDCCH_MON_ADAPT", Group.RELEASE, Kind.Choice(), R.string.nvram_sw_pdcch, R.string.nvram_sw_pdcch_about),

        Switch("SBP_R16_WUS", Group.POWER, onIsOne, R.string.nvram_sw_wus, R.string.nvram_sw_wus_about),
        Switch("SBP_NR_REL16_UAI_POWER_SAVING", Group.POWER, onIsOne, R.string.nvram_sw_uai, R.string.nvram_sw_uai_about),

        Switch("SBP_DISABLE_5G_SA_CALL_HO_TO_VOWIFI", Group.CALLS, onIsOne, R.string.nvram_sw_vowifi_sa, R.string.nvram_sw_vowifi_sa_about),

        srs("N78", "SA"), srs("N78", "NSA"), srs("N77", "SA"), srs("N77", "NSA"), srs("N41", "SA"), srs("N41", "NSA"),
    )

    /** A switch the database has: the record and the bits of its field. */
    class Found(val switch: Switch, val lid: NvramLid, val offset: Int, val bits: NvramBits.Field) {
        /** Its value in [bytes], a record of [lid]; null when the record is too short to hold it. */
        fun value(bytes: ByteArray): Long? = if (offset + bits.span > bytes.size) null else NvramBits.read(bytes, offset, bits)

        /** [bytes] with it set to [value]. */
        fun set(bytes: ByteArray, value: Long): ByteArray = NvramBits.write(bytes, offset, bits, value)

        /** Whether the app has changed any of its bits in [kept]. */
        fun touched(kept: NvramKept): Boolean =
            (0 until bits.span).any { i -> offset + i < kept.mask.size && ((kept.mask[offset + i].toLong() and 0xFF) and ((bits.mask ushr (8 * i)) and 0xFF)) != 0L }

        /** The values to pick from, [current] among them even where the list leaves it out. */
        fun choices(current: Long?): List<Long> {
            val top = NvramBits.valueMask(bits.width)
            val listed = when (val kind = switch.kind) {
                is Kind.Toggle -> listOf(kind.on, kind.off)
                is Kind.Count -> kind.range.toList()
                is Kind.Choice -> kind.values ?: bits.labels.keys.map { it.toLong() }.sorted()
                is Kind.Flags -> emptyList()
            }.filter { it in 0..top }
            return if (current == null || current in listed || switch.kind is Kind.Flags) listed else listed + current
        }
    }

    /** The switches [database] describes, in the catalogue's order; the first record that names a field wins. */
    fun found(database: MtkDatabase): List<Found> {
        val wanted = all.associateBy { it.field.uppercase() }
        val at = HashMap<String, Found>()
        for (lid in database.lids) {
            if (NvramGuard.lid(lid)) continue
            for (described in lid.bits) for (field in described.fields) {
                val switch = wanted[field.name.uppercase()] ?: continue
                if (field.width !in 1..32 || NvramGuard.field(field.name)) continue
                if (switch.field !in at) at[switch.field] = Found(switch, lid, described.offset, field)
            }
        }
        return all.mapNotNull { at[it.field] }
    }

    /** A value name as the database spells it, without the numbers it repeats ("3=3:3: Disable all UL CA"). */
    fun cleanLabel(label: String): String = label.replace(LEADING_NUMBERS, "").trim()

    private val LEADING_NUMBERS = Regex("^(\\s*\\d+\\s*:)+")
}
