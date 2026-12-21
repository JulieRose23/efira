package com.efira.app.modem.sec

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AT channel answers and NV names from a Pixel 9 (g5400c). */
class ShannonNvTest {
    @Test
    fun answersByCommand() {
        val output = listOf(
            "#0", "+GOOGGETNV: \"UECAPA_REL12_CATEGORY_DL\",0,\"12\"\r", "\r", "+GOOGGETNV: \"UECAPA_REL12_CATEGORY_DL\",1,\"14\"\r", "OK\r",
            "#1", "+GOOGGETNV: Invalid NV id or NV name", "ERROR",
            "#2", "+GOOGGETNV: \"PAL.UI.Selection (0=SHP, 1=TUI)\",0,\"01\"", "OK",
            "#3", "+GOOGGETNV: \"CAL.HEDGE.NV.U_L1.RxFreq5_Low\",0,\"03,00\"", "+GOOGGETNV: \"CAL.HEDGE.NV.U_L1.RxFreq5_Low\",1,\"05,11\"", "OK",
            "#4",
        ).joinToString("\n")
        val answers = ShannonNv.answers(output, 6)
        val category = answers[0]!!.value("UECAPA_REL12_CATEGORY_DL")!!
        assertEquals(listOf(0x12, 0x14), category.elements.map { it[0].toInt() })
        assertTrue(answers[1]!!.missing)
        assertNull(answers[1]!!.value("NO_SUCH"))
        // A name with commas and parentheses.
        assertArrayEquals(byteArrayOf(1), answers[2]!!.value("PAL.UI.Selection (0=SHP, 1=TUI)")!!.elements.single())
        assertEquals(listOf(3L, 0x1105L), answers[3]!!.value("CAL.HEDGE.NV.U_L1.RxFreq5_Low")!!.elements.map(ShannonNv::numberOf))
        // Started without an answer (timed out), and never started.
        assertFalse(answers[4]!!.ok)
        assertNull(answers[5])
    }

    /**
     * While another process holds the channel open, an answer left unread is taken for the next command's (Exynos 5400,
     * one unread "AT"): each later answer is the previous item's. That is no value, not an empty one.
     */
    @Test
    fun answersOutOfStepAreNoValues() {
        val output = listOf(
            "#0", "AT", "OK",
            "#1", "+GOOGGETNV: \"!SAEL3.Manual.Band.Select Enb/ Dis\",0,\"00\"", "OK",
            "#2", "+GOOGGETNV: \"GL3.Edge_Band_Config\",0,\"0F\"", "OK",
        ).joinToString("\n")
        val answers = ShannonNv.answers(output, 3)
        val asked = listOf("!SAEL3.Manual.Band.Select Enb/ Dis", "GL3.Edge_Band_Config", "UL3.Etc.max_band")
        assertEquals(listOf(null, null, null), asked.indices.map { answers[it]!!.value(asked[it]) })
        assertEquals(listOf(false, true, true), asked.indices.map { answers[it]!!.ofAnother(asked[it]) })
        // In step: its own value, and a missing item names none.
        assertFalse(answers[1]!!.ofAnother(asked[0]))
        assertFalse(ShannonNv.answers("#0\n+GOOGGETNV: Invalid NV id or NV name\nERROR", 1)[0]!!.ofAnother(asked[0]))
    }

    @Test
    fun theNameTableIsTheMostNameLikeStretchBetweenSourcePaths() {
        val strings = listOf("RX_REORD", "UECAPA_REL12_CATEGORY_DL", "LteRrcDb_UpdateSupportedBandCombBWDL", "../a/b.c") +
            (1..2500).map { "!NRCAPA.Band.N$it" } + listOf("Background \"1\"", "NASL3.BC.Use LLC (0=none)", "../c/d.c", "QOS_TEST_CPU_L00", "DS_TCS_GV_LTE_REL12_RRM") +
            // Binary noise between two paths: longer, with hardly a name in it.
            listOf("../e/f.c") + (1..9000).map { "x\"$it" } + listOf("../g/h.c")
        val names = ShannonNv.nameTable(strings.asSequence())
        assertEquals(2500 + 3, names.size)
        assertTrue("UECAPA_REL12_CATEGORY_DL" in names && "DS_TCS_GV_LTE_REL12_RRM" in names && "NASL3.BC.Use LLC (0=none)" in names)
        // Code strings, other prefixes, a name with quotes (no AT command can carry it).
        assertFalse("QOS_TEST_CPU_L00" in names || "RX_REORD" in names || "Background \"1\"" in names)
        // Sorted ignoring "!": "!NRCAPA…" after "NASL3…".
        assertTrue(names.indexOf("NASL3.BC.Use LLC (0=none)") < names.indexOf("!NRCAPA.Band.N1"))
    }

    @Test
    fun noTableNoNames() {
        assertEquals(listOf("UECAPA_UE_CATEGORY"), ShannonNv.nameTable(sequenceOf("../a.c", "X_Y", "../b.c", "UECAPA_UE_CATEGORY")))
    }

    /** A Pixel 9 in Germany: Vodafone (registered), 1&1, Telekom, E-Plus on LTE and NG-RAN. */
    @Test
    fun networkSearch() {
        val answer = listOf(
            "+COPS: (2,\"26202\",\"\",\"26202\",12),(1,\"26202\",\"\",\"26202\",7),(1,\"26223\",\"26223\",\"26223\",12),(1,\"Telekom.de\",\"Telekom.de\",\"26201\",12)," +
                "(1,\"E-Plus\",\"E-Plus\",\"26203\",12),(1,\"26223\",\"26223\",\"26223\",7),(1,\"Telekom.de\",\"Telekom.de\",\"26201\",7),(3,\"E-Plus\",\"E-Plus\",\"26203\",7),,(0-4),(0-2)",
            "OK",
        )
        val networks = ShannonNv.cops(answer)
        assertEquals(listOf("262 01", "262 02", "262 03", "262 23").sorted(), networks.map { it.plmn }.sorted())
        val vodafone = networks.first()
        assertEquals("262 02", vodafone.plmn)
        assertTrue(vodafone.serving)
        assertEquals(setOf(com.efira.app.modem.Rat.LTE, com.efira.app.modem.Rat.NR), vodafone.rats)
        // A name that is only the PLMN digits stays as is.
        assertEquals("26202", vodafone.name)
        assertEquals("Telekom.de", networks.first { it.mnc == 1 }.name)
        assertTrue(networks.first { it.mnc == 3 }.forbidden)
    }

    @Test
    fun bytes() {
        assertEquals("32,00,00,00", ShannonNv.hex(ShannonNv.bytesOf(50, 4)))
        assertArrayEquals(byteArrayOf(0x32, 0), ShannonNv.unhex("32,00"))
        assertNull(ShannonNv.unhex("32,G0"))
        assertNull(ShannonNv.unhex("100"))
    }

    @Test
    fun aSwitchIsOnWhenEveryElementTheFirmwareHasIsOn() {
        val tweak = ShannonTweaks.all.first { it.key == "nr_dc" }
        val one = byteArrayOf(1)
        val zero = byteArrayOf(0)
        assertEquals(false, tweak.state(mapOf("!NRCOMMON.NrDcSupport" to NvValue("!NRCOMMON.NrDcSupport", listOf(zero)), "!NRCOMMON.NrDcSupport_DS" to NvValue("x", listOf(one)))))
        assertEquals(true, tweak.state(mapOf("!NRCOMMON.NrDcSupport" to NvValue("x", listOf(one)), "!NRCOMMON.NrDcSupport_DS" to null)))
        assertNull(tweak.state(emptyMap()))
        // Off: the app's saved original first, else the switch's off value.
        val off = tweak.offWrites { name, _ -> if (name.endsWith("_DS")) byteArrayOf(7) else null }
        assertEquals(listOf(0, 7), off.map { it.value[0].toInt() })
        // The UE category, RRC Inactive and uplink segmentation only on the Pixel 9 and 10.
        val latest = ShannonTweaks.all.filter { it.devices != null }.map { it.key }.toSet()
        assertEquals(setOf("ue_category", "rrc_inactive", "ul_segmentation"), latest)
        assertTrue(ShannonTweaks.all.first { it.key == "rrc_inactive" }.fits("tokay"))
        assertTrue(ShannonTweaks.all.first { it.key == "rrc_inactive" }.fits("mustang"))
        assertFalse(ShannonTweaks.all.first { it.key == "rrc_inactive" }.fits("husky"))
        assertTrue(ShannonTweaks.all.first { it.key == "nr_dc" }.fits("oriole"))
        // Per SIM: element 1 of a UE capability NV and a "_DS" twin are SIM 2's.
        val ul = ShannonTweaks.all.first { it.key == "ul_256qam" }
        val read = mapOf(
            "UECAPA_REL14_UL_256QAM_SUPPORT" to NvValue("x", listOf(one, zero)),
            "UECAPA_REL15_FSULPCC_1_256Q" to NvValue("x", listOf(one)), "UECAPA_REL15_FSULPCC_1_256Q_DS" to NvValue("x", listOf(byteArrayOf(-1))),
        )
        assertEquals(true to false, ul.simStates(read))
        assertEquals(false, ul.state(read))
        // A capability without an off value stays when the app has no original.
        assertTrue(ShannonTweaks.all.first { it.key == "ue_category" }.offWrites { _, _ -> null }.isEmpty())
    }

    @Test
    fun theEvsSetIsOwnForBothSims() {
        val tweak = ShannonTweaks.all.single { it.key == "evs_swb" }
        val commands = tweak.onWrites().filter { "Payload-EVS" in it.name || "Audio" in it.name || "Operator" in it.name }.map { "${it.name}[${it.index}]=${ShannonNv.hex(it.value)}" }
        // With the carrier number of the configuration the set comes from, as such configuration files write it.
        assertEquals(
            listOf(
                "PSS.AIMS.Operator-Spec[0]=A9", "DS.PSS.AIMS.Operator-Spec[0]=A9",
                "PSS.AIMS.Audio.Capability[0]=05", "DS.PSS.AIMS.Audio.Capability[0]=05",
                "PSS.AIMS.Payload-EVS[0]=7F", "PSS.AIMS.Payload-EVS[1]=7E", "DS.PSS.AIMS.Payload-EVS[0]=7F", "DS.PSS.AIMS.Payload-EVS[1]=7E",
            ),
            commands,
        )
        assertEquals(68, tweak.items.size)
        assertEquals("02", ShannonNv.hex(tweak.items.first { it.name == "PSS.AIMS.EVS.Codec.Info" && it.index == 0 }.on))
        // As read from a phone: SIM 1 with its carrier's single payload, off; a set, not offered with a part missing.
        val read = tweak.items.groupBy { it.name }.mapValues { (name, items) -> NvValue(name, items.sortedBy { it.index }.map { it.on }) }
        assertEquals(true, tweak.state(read))
        assertEquals(true to true, tweak.simStates(read))
        val carrier = read + ("PSS.AIMS.Payload-EVS" to NvValue("x", listOf(byteArrayOf(0x7F), byteArrayOf(0))))
        assertEquals(false, tweak.state(carrier))
        assertEquals(false to true, tweak.simStates(carrier))
        assertNull(tweak.state(read - "DS.PSS.AIMS.EVS.Codec.Info"))
        // No off value of its own: only what the app saved is restored.
        assertTrue(tweak.offWrites { _, _ -> null }.isEmpty())
    }

    @Test
    fun theNrSwitchesOfTheAppsOwn() {
        // The modem's feature on is the switch off.
        val block = ShannonTweaks.all.single { it.key == "nr_scg_block" }
        val name = "OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING"
        assertEquals(listOf("$name[0]=00", "${name}_DS[0]=00"), block.onWrites().map { "${it.name}[${it.index}]=${ShannonNv.hex(it.value)}" })
        assertEquals(false, block.state(mapOf(name to NvValue(name, listOf(byteArrayOf(1))), "${name}_DS" to NvValue("x", listOf(byteArrayOf(1))))))
        assertEquals(listOf(1, 1), block.offWrites { _, _ -> null }.map { it.value[0].toInt() })
        // The SA band list: 29 bands, then the count; SIM 1's NV only (the menu uses it for both SIMs).
        val sa = ShannonTweaks.all.single { it.key == "nr_sa_bands" }
        val saWrites = sa.onWrites().map { "${it.name}[${it.index}]=${ShannonNv.hex(it.value)}" }
        assertEquals(30, saWrites.size)
        assertEquals("!NRRRC.SUPPORTED_NR_BAND_LIST[0]=01,00", saWrites.first())
        assertEquals("!NRRRC.SUPPORTED_NR_BAND_LIST[28]=05,01", saWrites[28])
        assertEquals("!NRRRC.NUM_SUPPORTED_NR_BAND_LIST[0]=1D,00", saWrites.last())
        assertTrue(sa.items.none { it.name.endsWith("_DS") })
        // A stock phone: n78 and n41, a count of two: off.
        val list = List(60) { ShannonNv.bytesOf(listOf(78L, 41L).getOrElse(it) { 0L }, 2) }
        val stockSa = mapOf(
            "!NRRRC.SUPPORTED_NR_BAND_LIST" to NvValue("x", list),
            "!NRRRC.NUM_SUPPORTED_NR_BAND_LIST" to NvValue("x", listOf(ShannonNv.bytesOf(2, 2))),
        )
        assertEquals(false, sa.state(stockSa))
    }

    @Test
    fun hpuePc15WritesBothBandTablesBeforeTheSharedCountAndRestoresTheirOriginals() {
        val tweak = ShannonTweaks.all.single { it.key == "hpue_pc1_5" }
        val sim1 = "!NRCOMM_PC1DOT5_SUPPORTED_BANDS"
        val sim2 = "!NRCOMM_PC1DOT5_SUPPORTED_BANDS_DS"
        val count = "!NRCOMM_PC1DOT5_SUPPORTED_BANDS_NUM"
        val commands = tweak.onWrites().map { "${it.name}[${it.index}]=${ShannonNv.hex(it.value)}" }
        assertEquals(
            listOf(
                "$sim1[0]=29,00", "$sim2[0]=29,00",
                "$sim1[1]=4D,00", "$sim2[1]=4D,00",
                "$sim1[2]=4E,00", "$sim2[2]=4E,00",
                "$count[0]=03",
            ),
            commands,
        )

        val disabled = mapOf(
            sim1 to NvValue(sim1, List(5) { byteArrayOf(0, 0) }),
            sim2 to NvValue(sim2, List(5) { byteArrayOf(0, 0) }),
            count to NvValue(count, listOf(byteArrayOf(1))),
        )
        assertEquals(false, tweak.state(disabled))
        assertNull(tweak.state(disabled - sim2))
        assertNull(tweak.state(disabled + (count to NvValue(count, listOf(byteArrayOf(1, 0))))))

        val enabled = tweak.onWrites().groupBy { it.name }.mapValues { (name, writes) -> NvValue(name, writes.map { it.value }) }
        assertEquals(true, tweak.state(enabled))
        val restored = tweak.offWrites { name, index -> disabled[name]?.elements?.getOrNull(index) }
        assertEquals(listOf("00,00", "00,00", "00,00", "00,00", "00,00", "00,00", "01"), restored.map { ShannonNv.hex(it.value) })
        assertTrue(tweak.offWrites { _, _ -> null }.isEmpty())
    }

    @Test
    fun stageBTweaksOrderCountsDetectSim2AndGateWidths() {
        val nrHpue = ShannonTweaks.all.single { it.key == "nr_hpue_pc2" }
        val nrWrites = nrHpue.onWrites()
        val numAt = nrWrites.indexOfFirst { it.name == "!NRCOMM_HPUE_SUPPORTED_BANDS_NUM" }
        assertEquals(10, numAt)
        val sim1Bands = List(10) { if (it < 5) nrWrites[it].value else byteArrayOf(0, 0) }
        val sim2On = List(10) { if (it >= 5) nrWrites[it].value else byteArrayOf(0, 0) }
        val partialMap = mapOf(
            "!NRCOMM_HPUE_SUPPORTED_BANDS" to NvValue("b", List(10) { if (it < 5) nrWrites[it].value else byteArrayOf(0, 0) }),
            "!NRCOMM_HPUE_SUPPORTED_BANDS_NUM" to NvValue("n", listOf(byteArrayOf(5), byteArrayOf(2))),
            "!NRCAPA_NSA_HPUE_SUPPORTED" to NvValue("s1", listOf(byteArrayOf(1))),
            "!NRCAPA_NSA_HPUE_SUPPORTED_DS" to NvValue("s2", listOf(byteArrayOf(0))),
            "!NRCAPA_NSA_HPUE_BANDS" to NvValue("b1", List(5) { nrWrites[it].value }),
            "!NRCAPA_NSA_HPUE_BANDS_DS" to NvValue("b2", List(5) { byteArrayOf(0, 0) }),
        )
        assertEquals(true to false, nrHpue.simStates(partialMap))
        assertEquals(false, nrHpue.state(partialMap))
        assertNull(nrHpue.state(partialMap + ("!NRCOMM_HPUE_SUPPORTED_BANDS_NUM" to NvValue("n", listOf(byteArrayOf(5, 0), byteArrayOf(5, 0))))))
        assertTrue(sim1Bands[0].contentEquals(byteArrayOf(0x26, 0x00)))
        assertTrue(sim2On[9].contentEquals(byteArrayOf(0x4E, 0x00)))

        val lteHpue = ShannonTweaks.all.single { it.key == "lte_hpue" }
        val lteWrites = lteHpue.onWrites()
        assertEquals(4, lteWrites.indexOfFirst { it.name == "!LTE.COMMON.HPUE.SUPPORTED_BANDS_NUM" })
        val lteRead = mapOf(
            "!LTE.COMMON.HPUE.SUPPORTED_BANDS" to NvValue("l", listOf(byteArrayOf(0x26), byteArrayOf(0x29), byteArrayOf(0), byteArrayOf(0), byteArrayOf(0x26), byteArrayOf(0), byteArrayOf(0), byteArrayOf(0))),
            "!LTE.COMMON.HPUE.SUPPORTED_BANDS_NUM" to NvValue("ln", listOf(byteArrayOf(2), byteArrayOf(1))),
        )
        assertEquals(true to false, lteHpue.simStates(lteRead))
        assertTrue(lteHpue.offWrites { _, _ -> null }.isEmpty())

        val qrb = ShannonTweaks.all.single { it.key == "nr_quick_rb" }
        val qrbRead = mapOf(
            "!SAEL3.NR_QUICK_RB_SUPPORT" to NvValue("a", listOf(byteArrayOf(1))),
            "!SAEL3_DS.NR_QUICK_RB_SUPPORT" to NvValue("b", listOf(byteArrayOf(0))),
        )
        assertEquals(true to false, qrb.simStates(qrbRead))

        val opti = ShannonTweaks.all.single { it.key == "opti_combo_off" }
        assertEquals(listOf(2, 2), opti.offWrites { _, _ -> null }.map { it.value[0].toInt() })
        assertEquals(listOf(0, 0), opti.onWrites().map { it.value[0].toInt() })

        // Width mismatch on a non-required-all tweak skips the bad element rather than falsely returning true/false.
        val simBand = ShannonTweaks.all.single { it.key == "sim_band_filter" }
        assertNull(simBand.state(mapOf("!NRRRC.SIM_BASED_BAND_LIST_SUPPORT" to NvValue("x", listOf(byteArrayOf(0, 0))))))
    }

    @Test
    fun untestedTweaksMatchHardwareAudit() {
        val untested = setOf(
            "lte_laa", "tbs_r12", "lte_ul_64qam", "lte_dl_256qam",
            "lte_4layer_tm3_tm4", "omc_plmn_filter", "vonr", "nr_ext_n77",
        )
        val tried = setOf(
            "lte_hpue", "overheating_ind", "sim_band_filter",
            "nr_hpue_pc2", "nr_quick_rb", "nr_bcs5", "opti_combo_off",
        )
        assertEquals(untested, ShannonTweaks.all.filter { !it.tested }.map { it.key }.toSet())
        assertTrue(tried.all { key -> ShannonTweaks.all.single { it.key == key }.tested })
    }
}
