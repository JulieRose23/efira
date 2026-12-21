package com.efira.app.modem.sec

import android.content.Context
import com.efira.app.modem.qc.ActiveLimit

/**
 * Read-only summary of active Shannon modem restrictions: carrier config fallback/mismatch (`cfg.db`),
 * NV-based band/mode/roaming/sub-band/OMC/HPUE/overheating limits, and `ap_plmn_mapping.binarypb` overlays.
 */
object ShannonLimits {
    const val MAPPING_FILE = "ap_plmn_mapping.binarypb"

    val NAMES: List<String> = listOf(
        "NR.CONFIG.MODE",
        "DS.NR.CONFIG.MODE",
        "NR.ENDC.MODE",
        "DS.NR.ENDC.MODE",
        "PSS.GMC_NrRoamingDisableType",
        "DS.PSS.GMC_NrRoamingDisableType",
        "PSS.CARRIER_RESTRICTED_STATUS",
        "!NRRRC.SIM_BASED_BAND_LIST_SUPPORT",
        "!NRRRC.SIM_OPERATOR_BAND_LIST",
        "!NRRRC.SIM_OPERATOR_BAND_LIST_DS",
        "!SAEL3.SIM_OPERATOR_BAND",
        "!NRRRC.SUBBAND_RESTRICTION_1",
        "!NRRRC.SUBBAND_RESTRICTION_1_BAND_1",
        "!NRRRC.SUBBAND_RESTRICTION_1_BAND_2",
        "!NRRRC.SUBBAND_RESTRICTION_1_BAND_3",
        "!NRRRC.SUBBAND_RESTRICTION_1_MCC_LIST",
        "!NRRRC.SUBBAND_RESTRICTION_2",
        "!NRRRC.SUBBAND_RESTRICTION_2_BAND_1",
        "!NRRRC.SUBBAND_RESTRICTION_2_BAND_2",
        "!NRRRC.SUBBAND_RESTRICTION_2_BAND_3",
        "!NRRRC.SUBBAND_RESTRICTION_2_MCC_LIST",
        "!NRRRC.SUBBAND_RESTRICTION_3",
        "!NRRRC.SUBBAND_RESTRICTION_3_BAND_1",
        "!NRRRC.SUBBAND_RESTRICTION_3_BAND_2",
        "!NRRRC.SUBBAND_RESTRICTION_3_BAND_3",
        "!NRRRC.SUBBAND_RESTRICTION_3_MCC_LIST",
        "OMC.BASED.NR.PLMN.ENABLE",
        "DS.OMC.BASED.NR.PLMN.ENABLE",
        "OMC.BASED.VONR.PLMN.ENABLE",
        "DS.OMC.BASED.VONR.PLMN.ENABLE",
        "OMC.BASED.DSS.PLMN.ENABLE",
        "DS.OMC.BASED.DSS.PLMN.ENABLE",
        "OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING",
        "OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING_DS",
        "OEM_GFEATURE_MMW_DISABLE_PER_CARRIER_SKU",
        "OEM_GFEATURE_MMW_DISABLE_PER_CARRIER_SKU_DS",
        "!NRCAPA_TEST_RESTRICT_FR1_TO_MAXCC",
        "UECAPA_REL14_OVERHEATING_IND_R14_SUPPORT",
    )

    fun read(
        context: Context,
        nv: ShannonNv,
        module: UeCapModule,
        combos: ShannonCombos,
        simPlmns: List<String> = emptyList(),
    ): List<ActiveLimit> {
        val info = runCatching { ShannonInfo.read(context) }.getOrNull()
        val values = runCatching { nv.read(NAMES) }.getOrDefault(emptyMap())
        val state = runCatching { module.state() }.getOrNull()
        val otherOwners = runCatching { module.owners(MAPPING_FILE) }.getOrDefault(emptyList())
        val mappingOwners = buildList {
            if (state != null && MAPPING_FILE in state.files) add(UeCapModule.ID)
            addAll(otherOwners)
        }.distinct()
        val comboResult = runCatching { combos.read() }.getOrNull()
        val resolvedCarrier = runCatching { UeCapMapping.resolve(module.read(MAPPING_FILE), simPlmns) }.getOrNull()
        val activeCarrier = resolvedCarrier ?: comboResult?.nrFile?.let { UeCapConfig.carrierOf(it) }
        val activeFiles = if (comboResult == null) {
            emptyList()
        } else if (resolvedCarrier != null && UeCapConfig.carrierOf(comboResult.nrFile) != resolvedCarrier) {
            val activeNr = UeCapConfig.variant(comboResult.nrFile)
                ?.let { UeCapConfig.fileName(resolvedCarrier, it) }
                ?.takeIf { runCatching { module.hasFile(it) }.getOrDefault(false) }
            listOfNotNull(activeNr, comboResult.lteFile)
        } else {
            comboResult.set.files
        }
        return analyze(info, values, mappingOwners, activeCarrier, activeFiles)
    }

    fun analyze(
        info: ShannonModemInfo?,
        nv: Map<String, NvValue?>,
        mappingOwners: List<String>,
        activeCarrier: String?,
        activeFiles: List<String>,
    ): List<ActiveLimit> {
        val out = ArrayList<ActiveLimit>()

        // 1. Carrier configuration wildcard or SIM/modem mismatch.
        if (info != null) {
            for (sim in info.sims) {
                val modemId = sim.modemId
                val simId = sim.simId
                when {
                    modemId == 0 -> out += ActiveLimit(
                        name = "Wildcard carrier config (SIM ${sim.slot + 1})",
                        path = "vendor.ril.modem.cfg.carrier_id${sim.slot}",
                        summary = "Using fallback wildcard config (#0)" +
                            (simId?.let { " instead of ${info.config(it)?.name ?: "#$it"}" } ?: ""),
                    )
                    modemId != null && simId != null && simId != modemId -> out += ActiveLimit(
                        name = "Carrier config mismatch (SIM ${sim.slot + 1})",
                        path = "vendor.ril.modem.cfg.carrier_id${sim.slot}",
                        summary = "Running ${info.config(modemId)?.name ?: "#$modemId"}, SIM matched ${info.config(simId)?.name ?: "#$simId"}",
                    )
                }
            }
        }

        // 2. NR mode & EN-DC restrictions.
        val nrModes = simPair(nv, "NR.CONFIG.MODE", "DS.NR.CONFIG.MODE")
            .filter { it.second != 0x11L }
        if (nrModes.isNotEmpty()) {
            out += ActiveLimit(
                name = "NR mode restricted",
                path = "NR.CONFIG.MODE",
                summary = nrModes.joinToString(", ") { (sim, v) -> "$sim: ${nrModeText(v)}" },
            )
        }
        val endcOff = simPair(nv, "NR.ENDC.MODE", "DS.NR.ENDC.MODE")
            .filter { it.second == 0L }
            .map { it.first }
        if (endcOff.isNotEmpty()) {
            out += ActiveLimit(
                name = "EN-DC disabled",
                path = "NR.ENDC.MODE",
                summary = "Off on ${endcOff.joinToString(", ")}",
            )
        }

        // 3. NR roaming disable type (0x08 / 0x00 unrestricted).
        val roaming = simPair(nv, "PSS.GMC_NrRoamingDisableType", "DS.PSS.GMC_NrRoamingDisableType")
            .filter { it.second != 0x08L && it.second != 0x00L }
        if (roaming.isNotEmpty()) {
            out += ActiveLimit(
                name = "NR roaming restriction",
                path = "PSS.GMC_NrRoamingDisableType",
                summary = roaming.joinToString(", ") { (sim, v) -> "$sim: 0x%02X".format(v) },
            )
        }

        // 4. Carrier restricted status.
        val restricted = nv["PSS.CARRIER_RESTRICTED_STATUS"]?.elements.orEmpty()
            .mapIndexedNotNull { idx, bytes -> ShannonNv.numberOf(bytes).takeIf { it != 0L }?.let { "SIM ${idx + 1}" to it } }
        if (restricted.isNotEmpty()) {
            out += ActiveLimit(
                name = "Carrier restricted status",
                path = "PSS.CARRIER_RESTRICTED_STATUS",
                summary = restricted.joinToString(", ") { (sim, v) -> "$sim: 0x%02X".format(v) },
            )
        }

        // 5. SIM-based NR / LTE band filters.
        if (byte0(nv, "!NRRRC.SIM_BASED_BAND_LIST_SUPPORT") == 1L) {
            val sim1 = nonZeroNumbers(nv["!NRRRC.SIM_OPERATOR_BAND_LIST"]).map { "n$it" }
            val sim2 = nonZeroNumbers(nv["!NRRRC.SIM_OPERATOR_BAND_LIST_DS"]).map { "n$it" }
            val summary = buildList {
                if (sim1.isNotEmpty()) add("SIM 1: ${sim1.joinToString(", ")}")
                if (sim2.isNotEmpty()) add("SIM 2: ${sim2.joinToString(", ")}")
            }.joinToString("; ").ifEmpty { "Enabled (band list empty)" }
            out += ActiveLimit(
                name = "SIM NR band filter",
                path = "!NRRRC.SIM_BASED_BAND_LIST_SUPPORT",
                summary = summary,
            )
        }
        val lteSimBands = nonZeroNumbers(nv["!SAEL3.SIM_OPERATOR_BAND"]).map { "B$it" }
        if (lteSimBands.isNotEmpty()) {
            out += ActiveLimit(
                name = "SIM LTE band list",
                path = "!SAEL3.SIM_OPERATOR_BAND",
                summary = lteSimBands.joinToString(", "),
            )
        }

        // 6. NR sub-band restrictions (_1.._3, up to 3 bands each).
        for (i in 1..3) {
            val base = "!NRRRC.SUBBAND_RESTRICTION_$i"
            val counts = nv[base]?.elements?.map { ShannonNv.numberOf(it) }.orEmpty()
            if (counts.none { it > 0 }) continue
            val bands = (1..3).mapNotNull { slot ->
                nv["${base}_BAND_$slot"]?.elements?.firstOrNull()?.let(ShannonNv::numberOf)?.takeIf { it > 0 }
            }.distinct().map { "n$it" }
            val mccs = nonZeroNumbers(nv["${base}_MCC_LIST"]).map { it.toInt() }.sorted().distinct()
            val parts = buildList {
                if (bands.isNotEmpty()) add(bands.joinToString(", "))
                if (mccs.isNotEmpty()) add("MCC ${formatRanges(mccs)}")
                if (isEmpty()) add(counts.joinToString("/") { it.toString() })
            }
            out += ActiveLimit(
                name = "Sub-band restriction #$i",
                path = base,
                summary = parts.joinToString(" · "),
            )
        }

        // 7. OMC PLMN filters (NR / VoNR / DSS).
        val omcParts = buildList {
            for ((label, base) in listOf("NR" to "OMC.BASED.NR.PLMN.ENABLE", "VoNR" to "OMC.BASED.VONR.PLMN.ENABLE", "DSS" to "OMC.BASED.DSS.PLMN.ENABLE")) {
                val sims = simPair(nv, base, "DS.$base").filter { it.second == 1L }.map { it.first }
                if (sims.isNotEmpty()) add("$label (${sims.joinToString(", ")})")
            }
        }
        if (omcParts.isNotEmpty()) {
            out += ActiveLimit(
                name = "OMC PLMN filter",
                path = "OMC.BASED.*.PLMN.ENABLE",
                summary = omcParts.joinToString("; "),
            )
        }

        // 8. Dynamic NSA NR cell blocking.
        val blocking = simPair(nv, "OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING", "OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING_DS")
            .filter { it.second == 1L }
            .map { it.first }
        if (blocking.isNotEmpty()) {
            out += ActiveLimit(
                name = "Dynamic NSA cell blocking",
                path = "OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING",
                summary = "Active on ${blocking.joinToString(", ")}",
            )
        }

        // 9. mmWave disabled per carrier/SKU.
        val mmwOff = simPair(nv, "OEM_GFEATURE_MMW_DISABLE_PER_CARRIER_SKU", "OEM_GFEATURE_MMW_DISABLE_PER_CARRIER_SKU_DS")
            .filter { it.second == 1L }
            .map { it.first }
        if (mmwOff.isNotEmpty()) {
            out += ActiveLimit(
                name = "mmWave disabled per SKU",
                path = "OEM_GFEATURE_MMW_DISABLE_PER_CARRIER_SKU",
                summary = "Disabled on ${mmwOff.joinToString(", ")} (0x01)",
            )
        }

        // 10. FR1 max CC cap.
        byte0(nv, "!NRCAPA_TEST_RESTRICT_FR1_TO_MAXCC")?.takeIf { it > 0L }?.let { cap ->
            out += ActiveLimit(
                name = "FR1 max CC cap",
                path = "!NRCAPA_TEST_RESTRICT_FR1_TO_MAXCC",
                summary = "Limited to $cap CC",
            )
        }

        // 11. Overheating assistance.
        val overheat = nv["UECAPA_REL14_OVERHEATING_IND_R14_SUPPORT"]?.elements.orEmpty()
            .mapIndexedNotNull { idx, bytes -> if (ShannonNv.numberOf(bytes) == 1L) "SIM ${idx + 1}" else null }
        if (overheat.isNotEmpty()) {
            out += ActiveLimit(
                name = "Overheating assistance",
                path = "UECAPA_REL14_OVERHEATING_IND_R14_SUPPORT",
                summary = "Active on ${overheat.joinToString(", ")}",
            )
        }

        // 12. ap_plmn_mapping.binarypb root-module override.
        if (mappingOwners.isNotEmpty()) {
            val detail = buildString {
                append("Overridden by ${mappingOwners.joinToString(", ")}")
                if (activeCarrier != null) append(" → $activeCarrier")
                if (activeFiles.isNotEmpty()) append(" (${activeFiles.joinToString(", ")})")
            }
            out += ActiveLimit(
                name = "PLMN mapping override",
                path = "/vendor/firmware/uecapconfig/$MAPPING_FILE",
                summary = detail,
            )
        }

        return out
    }

    private fun byte0(nv: Map<String, NvValue?>, name: String): Long? =
        nv[name]?.elements?.firstOrNull()?.let(ShannonNv::numberOf)

    private fun simPair(nv: Map<String, NvValue?>, sim1: String, sim2: String): List<Pair<String, Long>> = buildList {
        byte0(nv, sim1)?.let { add("SIM 1" to it) }
        byte0(nv, sim2)?.let { add("SIM 2" to it) }
    }

    private fun nonZeroNumbers(value: NvValue?): List<Long> =
        value?.elements.orEmpty().map(ShannonNv::numberOf).filter { it != 0L }

    private fun nrModeText(value: Long): String = when (value) {
        0x00L -> "NR off (0x00)"
        0x01L -> "NSA only (0x01)"
        0x10L -> "SA only (0x10)"
        else -> "0x%02X".format(value)
    }

    internal fun formatRanges(values: List<Int>): String {
        if (values.isEmpty()) return ""
        val out = ArrayList<String>()
        var start = values[0]
        var end = values[0]
        for (i in 1 until values.size) {
            val v = values[i]
            if (v == end + 1) {
                end = v
            } else {
                out += if (start == end) "$start" else "$start–$end"
                start = v
                end = v
            }
        }
        out += if (start == end) "$start" else "$start–$end"
        return out.joinToString(", ")
    }
}
