package com.efira.app.modem.sec

/**
 * An NV element a switch sets: [on] when on; [off] when turned off and the app saved no original (null: left as is).
 */
class TweakItem(val name: String, val index: Int, val on: ByteArray, val off: ByteArray?)

/**
 * A modem NV switch: [key] selects its title and note in the app's strings; [devices] lists the phones (Build.DEVICE)
 * it is offered on, null for all. [requiresAllItems]: the elements only work as a set. [tested]: false when the switch
 * has not been toggled on hardware.
 */
class ShannonTweak(
    val key: String,
    val items: List<TweakItem>,
    val devices: Set<String>? = null,
    val requiresAllItems: Boolean = false,
    val tested: Boolean = true,
) {
    fun fits(device: String): Boolean = devices == null || device in devices

    /** True when every present element holds its on value; null when the firmware can't apply the switch. */
    fun state(values: Map<String, NvValue?>): Boolean? {
        val present = items.mapNotNull { item ->
            values[item.name]?.elements?.getOrNull(item.index)?.takeIf { it.size == item.on.size }?.let { item to it }
        }
        if (present.isEmpty()) return null
        if (requiresAllItems && present.size != items.size) return null
        return present.all { (item, value) -> value.contentEquals(item.on) }
    }

    /**
     * The state of SIM 1 and SIM 2 separately (null: no element of that SIM in this firmware). Each SIM's carrier
     * configuration sets its own values, so they may differ; the switch is on only when both are.
     */
    fun simStates(values: Map<String, NvValue?>): Pair<Boolean?, Boolean?> {
        val present = items.mapNotNull { item -> values[item.name]?.elements?.getOrNull(item.index)?.let { item to it } }
        fun of(sim: Int) = present.filter { (item, _) -> simOf(item) == sim }.takeIf { it.isNotEmpty() }?.all { (item, value) -> value.contentEquals(item.on) }
        return of(0) to of(1)
    }

    /** The writes that turn it on. */
    fun onWrites(): List<NvWrite> = items.map { NvWrite(it.name, it.index, it.on) }

    /** The writes that turn it off: the original the app saved, else the item's own off value. */
    fun offWrites(original: (String, Int) -> ByteArray?): List<NvWrite> =
        items.mapNotNull { item -> (original(item.name, item.index) ?: item.off)?.let { NvWrite(item.name, item.index, it) } }

    private companion object {
        /** SIM 2's: a `…_DS` / `DS.…` / `…_DS.…` NV, element 1 of a UE capability NV, or the second half of split HPUE tables. */
        fun simOf(item: TweakItem): Int = when {
            item.name.endsWith("_DS") || item.name.startsWith("DS.") || "_DS." in item.name -> 1
            item.index == 1 && (item.name.startsWith("UECAPA_") || item.name.startsWith("NB_UECAPA_")) -> 1
            item.name == "!NRCOMM_HPUE_SUPPORTED_BANDS_NUM" && item.index == 1 -> 1
            item.name == "!NRCOMM_HPUE_SUPPORTED_BANDS" && item.index in 5..9 -> 1
            item.name == "!LTE.COMMON.HPUE.SUPPORTED_BANDS_NUM" && item.index == 1 -> 1
            item.name == "!LTE.COMMON.HPUE.SUPPORTED_BANDS" && item.index in 4..7 -> 1
            else -> 0
        }
    }
}

/**
 * The modem NV switches the app offers: UE capability filters and features (mmWave left out).
 * Element 0 / 1 of a `UECAPA_…` NV is SIM 1 / SIM 2; other NV have a `…_DS` or `DS.…` twin for SIM 2. UE category,
 * RRC Inactive and uplink segmentation only on the Pixel 9 and 10 (Exynos 5400): older modems may have the NV but not
 * the feature.
 * - EVS super-wideband: one carrier's EVS set from the firmware (Softbank's: EVS on, a super-wideband payload first,
 *   wideband second; `Codec.Info[0]` is 2 where every shipped configuration has 1) plus that carrier's number, 0xA9,
 *   in `PSS.AIMS.Operator-Spec`. The number identifies a carrier (Vodafone DE 0x29, Telekom 0x28), not flags, and
 *   selects the modem's IMS behaviour. Off restores what the app found, the SIM's own number included.
 * - SA band list: the SIM 1 NV only, since the engineering menu's "Multi Band Selection" (and so the app's forcing)
 *   uses that one list for both SIMs. What the `_DS` list is for is unknown, so it is left alone.
 * - NR cell blocking after repeated SCG failures (15 within 120 s block a cell for 180–540 s,
 *   `OEM_GFEATURE_FR1_BLOCKING_…`), found on an Exynos 5400.
 * - Not offered: NR receive antennas (`!NRL1.RXD.ONERX/TWORX[.IDLE].SINR.H/L`, dB; one antenna above 17, two above 9).
 *   The modem drops to fewer only while idle and returns to four with traffic, so forcing four gains nothing
 *   measurable and costs battery.
 */
object ShannonTweaks {
    /** The Pixel 9 and 10 families (Build.DEVICE). */
    private val PIXEL_9_10 = setOf("tokay", "caiman", "komodo", "comet", "tegu", "frankel", "blazer", "mustang", "rango")

    private val ON = byteArrayOf(1)
    private val OFF = byteArrayOf(0)

    private val HPUE_BANDS = listOf(41, 77, 78)
    private val HPUE_PC2_BANDS = listOf(38, 40, 41, 77, 78)
    private val LTE_HPUE_BANDS = listOf(38, 41)

    /** NR bands written to the SA list. */
    private val SA_BANDS = listOf(1, 2, 3, 5, 7, 8, 12, 14, 20, 25, 26, 28, 29, 30, 38, 40, 41, 48, 66, 70, 71, 75, 77, 78, 79, 257, 258, 260, 261)

    /** Both SIMs' elements of a UECAPA NV set to [on] / [off]. */
    private fun both(name: String, on: ByteArray, off: ByteArray?) = listOf(TweakItem(name, 0, on, off), TweakItem(name, 1, on, off))

    /** An NV and its `_DS` twin. */
    private fun twin(name: String, on: ByteArray, off: ByteArray?) = listOf(TweakItem(name, 0, on, off), TweakItem(name + "_DS", 0, on, off))

    /** An IMS NV of both SIMs (`PSS.AIMS.…` and its `DS.` twin), element by element. */
    private fun ims(name: String, vararg values: Int) =
        listOf("PSS.AIMS.$name", "DS.PSS.AIMS.$name").flatMap { nv -> values.mapIndexed { index, value -> TweakItem(nv, index, byteArrayOf(value.toByte()), null) } }

    private val FGIS = listOf(
        "UECAPA_FGI31", "UECAPA_REL10_FGI41", "UECAPA_REL10_TM9_WITH_8TX", "UECAPA_XDD_FGI21", "UECAPA_XDD_FGI31", "UECAPA_XDD_REL10_FGI41",
    ) + (101..115).flatMap { listOf("UECAPA_REL10_FGI$it", "UECAPA_XDD_REL10_FGI$it") }

    val all: List<ShannonTweak> = listOf(
        // Capability enquiry filters.
        ShannonTweak("requested_bands", both("UECAPA_REL11_FREQ_BAND_RETRIEVAL", OFF, ON)),
        ShannonTweak("max_ccs", both("UECAPA_REL13_MAXIMUM_CCS_RETRIEVAL", OFF, ON)),
        ShannonTweak("skip_fallback", both("UECAPA_REL13_REQUEST_SKIP_FALLBACKCOMB", OFF, ON) + both("UECAPA_REL14_DIFF_FALLBACKCOMB", OFF, ON)),
        ShannonTweak("reduced_format", both("UECAPA_REL13_REQUEST_REDUCED_FORMAT", OFF, ON)),
        // Features.
        ShannonTweak(
            "ul_256qam",
            both("UECAPA_REL14_UL_256QAM_SUPPORT", ON, OFF) + twin("UECAPA_REL15_FSULPCC_1_256Q", ON, OFF) + twin("UECAPA_REL15_FSULPCC_2_256Q", ON, OFF),
        ),
        ShannonTweak("tbs_33b", both("UECAPA_REL14_ALTERNATIVE_TBS_INDEX_R14_SUPPORT", ON, OFF)),
        ShannonTweak(
            "ue_category",
            both("UECAPA_UE_CATEGORY", byteArrayOf(0x0C), null) + both("UECAPA_REL12_CATEGORY_DL", byteArrayOf(0x14), null) +
                both("UECAPA_REL12_CATEGORY_UL", byteArrayOf(0x12), null),
            PIXEL_9_10,
        ),
        ShannonTweak("lte_fgis", FGIS.flatMap { both(it, ON, null) }),
        ShannonTweak("tm9_refsig", both("UECAPA_PHY_UE_SPECIFIC_REF_SIG_SUPPORT", ON, OFF).take(1)),
        ShannonTweak("tx_antenna_selection", both("UECAPA_PHY_UE_TX_ANTENNASEL_SUPPORT", ON, OFF).take(1)),
        ShannonTweak("volte_bitrate", both("UECAPA_REL14_RECOMM_BIT_RATE", ON, OFF) + both("UECAPA_REL14_RECOMM_BIT_RATE_QUERY", ON, OFF)),
        ShannonTweak("lte_laa", both("UECAPA_REL13_DOWNLINK_LAA_SUPPORT", ON, OFF), tested = false),
        ShannonTweak("tbs_r12", both("UECAPA_REL12_ALTERNATIVE_TBS_INDICES_R12_SUPPORT", ON, OFF), tested = false),
        ShannonTweak("lte_ul_64qam", both("UECAPA_REL12_UL_64QAM_BAND_SUPPORT", ON, OFF), tested = false),
        ShannonTweak("lte_dl_256qam", both("UECAPA_REL12_DL_256QAM_BAND_SUPPORT", ON, OFF), tested = false),
        ShannonTweak("lte_4layer_tm3_tm4", both("UECAPA_REL10_FOURLAYER_TM3TM4", ON, OFF), tested = false),
        ShannonTweak(
            "lte_hpue",
            LTE_HPUE_BANDS.mapIndexed { index, band -> TweakItem("!LTE.COMMON.HPUE.SUPPORTED_BANDS", index, byteArrayOf(band.toByte()), null) } +
                LTE_HPUE_BANDS.mapIndexed { index, band -> TweakItem("!LTE.COMMON.HPUE.SUPPORTED_BANDS", 4 + index, byteArrayOf(band.toByte()), null) } +
                listOf(
                    TweakItem("!LTE.COMMON.HPUE.SUPPORTED_BANDS_NUM", 0, byteArrayOf(LTE_HPUE_BANDS.size.toByte()), null),
                    TweakItem("!LTE.COMMON.HPUE.SUPPORTED_BANDS_NUM", 1, byteArrayOf(LTE_HPUE_BANDS.size.toByte()), null),
                ),
            requiresAllItems = true,
        ),
        ShannonTweak("overheating_ind", both("UECAPA_REL14_OVERHEATING_IND_R14_SUPPORT", OFF, ON)),
        ShannonTweak(
            "evs_swb",
            ims("Operator-Spec", 0xA9) + ims("Audio.Capability", 5) + ims("Payload-EVS", 0x7F, 0x7E) + ims("EVS.BW.Info", 3, 2) + ims("EVS.BR.Min", 4, 1) +
                ims("EVS.BR.Max", 7, 7) + ims("EVS.ChAwRecv", 2, 2) +
                ims("EVS.Codec.Info", 2, 15, 15, 15, 1, 1, 0, 4, 7, 0, 0, 0, 0, 6, 0, 0, 1, 1, 2, 0, 2, 0),
            requiresAllItems = true,
        ),
        ShannonTweak("all_lte_bands", listOf(
            TweakItem("!SAEL3.UPDATE_MCC_BAND_ENABLE", 0, OFF, null), TweakItem("!SAEL3.ALL_RF_BAND_SUPPORT", 0, ON, null),
        ) + twin("OEM_GFEATURE_ENABLE_FCC_BANDS", OFF, null)),
        // 5G.
        ShannonTweak("nr_modes", listOf(TweakItem("NR.CONFIG.MODE", 0, byteArrayOf(0x11), null), TweakItem("DS.NR.CONFIG.MODE", 0, byteArrayOf(0x11), null))),
        ShannonTweak(
            "nr_sa_bands",
            SA_BANDS.mapIndexed { index, band -> TweakItem("!NRRRC.SUPPORTED_NR_BAND_LIST", index, ShannonNv.bytesOf(band.toLong(), 2), null) } +
                TweakItem("!NRRRC.NUM_SUPPORTED_NR_BAND_LIST", 0, ShannonNv.bytesOf(SA_BANDS.size.toLong(), 2), null),
            requiresAllItems = true,
        ),
        ShannonTweak("nr_roaming", listOf(TweakItem("PSS.GMC_NrRoamingDisableType", 0, byteArrayOf(0x08), null), TweakItem("DS.PSS.GMC_NrRoamingDisableType", 0, byteArrayOf(0x08), null))),
        ShannonTweak("nr_dc", twin("!NRCOMMON.NrDcSupport", ON, OFF)),
        ShannonTweak("nr_scg_block", twin("OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING", OFF, ON)),
        ShannonTweak("sim_band_filter", listOf(TweakItem("!NRRRC.SIM_BASED_BAND_LIST_SUPPORT", 0, OFF, ON))),
        ShannonTweak(
            "omc_plmn_filter",
            listOf(
                "OMC.BASED.NR.PLMN.ENABLE", "DS.OMC.BASED.NR.PLMN.ENABLE",
                "OMC.BASED.VONR.PLMN.ENABLE", "DS.OMC.BASED.VONR.PLMN.ENABLE",
                "OMC.BASED.DSS.PLMN.ENABLE", "DS.OMC.BASED.DSS.PLMN.ENABLE",
            ).map { TweakItem(it, 0, OFF, ON) },
            tested = false,
        ),
        ShannonTweak(
            "vonr",
            twin("!NRCAPA.Gen.VoiceOverNr", ON, OFF) +
                both("UECAPA_REL15_IMS_VONR_FR1_SUPPORT", ON, OFF) +
                listOf(
                    TweakItem("PSS.AIMS.VONR_CAPABILITY_INFO", 0, ON, OFF),
                    TweakItem("DS.PSS.AIMS.VONR_CAPABILITY_INFO", 0, ON, OFF),
                ),
            tested = false,
        ),
        ShannonTweak(
            "nr_hpue_pc2",
            HPUE_PC2_BANDS.mapIndexed { index, band -> TweakItem("!NRCOMM_HPUE_SUPPORTED_BANDS", index, ShannonNv.bytesOf(band.toLong(), 2), null) } +
                HPUE_PC2_BANDS.mapIndexed { index, band -> TweakItem("!NRCOMM_HPUE_SUPPORTED_BANDS", 5 + index, ShannonNv.bytesOf(band.toLong(), 2), null) } +
                listOf(
                    TweakItem("!NRCOMM_HPUE_SUPPORTED_BANDS_NUM", 0, byteArrayOf(HPUE_PC2_BANDS.size.toByte()), null),
                    TweakItem("!NRCOMM_HPUE_SUPPORTED_BANDS_NUM", 1, byteArrayOf(HPUE_PC2_BANDS.size.toByte()), null),
                ) +
                twin("!NRCAPA_NSA_HPUE_SUPPORTED", ON, null) +
                HPUE_PC2_BANDS.flatMapIndexed { index, band ->
                    val value = ShannonNv.bytesOf(band.toLong(), 2)
                    listOf(
                        TweakItem("!NRCAPA_NSA_HPUE_BANDS", index, value, null),
                        TweakItem("!NRCAPA_NSA_HPUE_BANDS_DS", index, value, null),
                    )
                },
            requiresAllItems = true,
        ),
        ShannonTweak(
            "hpue_pc1_5",
            HPUE_BANDS.flatMapIndexed { index, band ->
                val value = ShannonNv.bytesOf(band.toLong(), 2)
                listOf(
                    TweakItem("!NRCOMM_PC1DOT5_SUPPORTED_BANDS", index, value, null),
                    TweakItem("!NRCOMM_PC1DOT5_SUPPORTED_BANDS_DS", index, value, null),
                )
            } + TweakItem("!NRCOMM_PC1DOT5_SUPPORTED_BANDS_NUM", 0, byteArrayOf(HPUE_BANDS.size.toByte()), null),
            requiresAllItems = true,
        ),
        ShannonTweak("rrc_inactive", twin("!NRCAPA_INACTIVE_STATE", ON, OFF), PIXEL_9_10),
        ShannonTweak("ul_segmentation", both("UECAPA_REL16_UL_RRC_SEGMENTATION_SUPPORT", ON, OFF) + twin("!NRRRC_R16_UL_RRC_SEGMENTATION", ON, OFF), PIXEL_9_10),
        ShannonTweak("srs_tx_switch", listOf(TweakItem("!NRCAPA.Gen.SrsTxSwitch", 0, ON, OFF))),
        ShannonTweak("bwp_numerology", twin("!NRCAPA.Band.BwpSameNumerology", ON, OFF) + twin("!NRCAPA.Band.BwpDiffNumerology", ON, OFF)),
        ShannonTweak("nr_trs_50", listOf(TweakItem("UECAPA_NR_RF_BAND_FR1_MIMO_CSIRS_TRACK_MAX_CONFIG_RSETS_ALLCC", 0, byteArrayOf(50, 0), null))),
        ShannonTweak("nr_rel17", twin("!NRRRC_INSERT_TEST_AS_RELEASE_VER", byteArrayOf(2, 0, 0, 0), null)),
        ShannonTweak(
            "nr_quick_rb",
            listOf(
                TweakItem("!SAEL3.NR_QUICK_RB_SUPPORT", 0, ON, OFF),
                TweakItem("!SAEL3_DS.NR_QUICK_RB_SUPPORT", 0, ON, OFF),
            ),
        ),
        ShannonTweak("nr_bcs5", twin("!NRRRC_R17_BCS5", ON, OFF)),
        ShannonTweak("nr_ext_n77", twin("!NRRRC_R17_EXTENDED_BAND_N77_2", ON, OFF), tested = false),
        ShannonTweak("opti_combo_off", twin("OEM_GFEATURE_OPTI_COMBO_LEVEL", OFF, byteArrayOf(2))),
        ShannonTweak("logged_meas", listOf(TweakItem("!LTEL3.LTERRC_LOGGED_MEAS", 0, ON, OFF))),
    )

    /** All NV the switches touch, read together for their state. */
    val names: List<String> get() = all.flatMap { tweak -> tweak.items.map { it.name } }.distinct()
}
