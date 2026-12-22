package com.efira.app.modem.qc

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The helper's `stats` reply as the app reads it: the Efira-specific fields. */
class DiagStatsTest {
    @Test
    fun whatThePhoneReportedOfTheChannel() {
        val stats = DiagStats.parse(
            JSONObject(
                """{"ok":true,"ms":1000,"carriers":[
                {"slot":0,"earfcn":1500,"pci":51,"state":2,"tb":10,"mbps":1.5,"cp":[42,0],"cqi0":10.6,"cqi1":8.7,"pmi":1,"ri":2,"rank":1,"tm":4,"ranks":[6,4,0,0],"ft":[222757,222759],"ul_hop":0,"ul_ant":1,"ul_ecp":false},
                {"slot":1,"earfcn":3050,"pci":9,"state":2,"tb":0,"mbps":0,"cqi0":7}],"nr":[],
                "lte_nb":[[1500,52,-110.5,-17.2,-4.5],[1500,60,-118.0,null,null]]}""",
            ),
        )
        val primary = stats.forPcell(1500, 51)!!
        assertEquals(10.6, primary.cqi0!!, 1e-9)
        assertEquals(8.7, primary.cqi1!!, 1e-9)
        assertEquals(1, primary.pmi)
        // The rank the phone requests differs from the rank the cell transmits with.
        assertEquals(2, primary.reportedRank)
        assertEquals(1, primary.rank)
        assertEquals(listOf(42L, 0L), primary.prefixes)
        // UL cyclic prefix as B164 configured it (normal); a carrier the helper doesn't report has none.
        assertEquals(false, primary.ulExtendedPrefix)
        // Frame timing of RX 0 and 1 (Ts) and PUSCH hopping (off).
        assertEquals(listOf(222757L, 222759L), primary.frameTiming)
        assertEquals(0, primary.ulHopping)
        assertEquals(1, primary.ulAntennas)
        val secondary = stats.forScell(3050, 9)!!
        assertEquals(7.0, secondary.cqi0!!, 1e-9)
        assertNull(secondary.cqi1)
        assertNull(secondary.pmi)
        assertNull(secondary.reportedRank)
        assertNull(secondary.prefixes)
        assertNull(secondary.ulExtendedPrefix)
        assertNull(secondary.frameTiming)
        assertNull(secondary.ulHopping)
        assertNull(secondary.ulAntennas)
        // Neighbours measured beside the serving cells: the only source of a neighbour's SINR.
        assertEquals(listOf(DiagLteNeighbour(1500, 52, -110.5, -17.2, -4.5), DiagLteNeighbour(1500, 60, -118.0, null, null)), stats.lteNeighbours)
        assertEquals(emptyList<DiagLteNeighbour>(), DiagStats.parse(JSONObject("""{"carriers":[]}""")).lteNeighbours)
    }

    @Test
    fun rateByCodeword() {
        val stats = DiagStats.parse(
            JSONObject(
                """{"ok":true,"ms":1000,"carriers":[
                {"slot":0,"earfcn":1500,"pci":51,"state":2,"tb":800,"mbps":80.0,"mbps_sched":82.2,"mbps_cw":[42.4,39.8],"mcs_cw":[24.6,23.1],"mod":"64QAM","mod_cw":["64QAM","16QAM"]},
                {"slot":1,"earfcn":3050,"pci":9,"state":2,"tb":0,"mbps":0},
                {"slot":2,"earfcn":6300,"pci":238,"state":2,"tb":200,"mbps":20.0,"mbps_cw":[20.0,0.0],"mcs_cw":[17.5,null],"mod_cw":["256QAM",null]}],"nr":[]}""",
            ),
        )
        // The scheduled rate split by each TB's index; the two sum to the carrier's.
        val primary = stats.forPcell(1500, 51)!!
        assertEquals(listOf(42.4, 39.8), primary.cwMbps)
        assertEquals(primary.mbps, primary.cwMbps!!.sum(), 1e-9)
        assertEquals(listOf(24.6, 23.1), primary.cwMcs)
        // Nothing scheduled: no split (older helpers send none either).
        assertNull(stats.forScell(3050, 9)!!.cwMbps)
        assertNull(stats.forScell(3050, 9)!!.cwMcs)
        // Rank 1: the second codeword got no block, so no MCS.
        assertEquals(listOf(17.5, null), stats.forScell(6300, 238)!!.cwMcs)
        // Each codeword's modulation; none for the second at rank 1 or without a block.
        assertEquals(listOf("64QAM", "16QAM"), primary.cwModulation)
        assertEquals(listOf("256QAM", null), stats.forScell(6300, 238)!!.cwModulation)
        assertNull(stats.forScell(3050, 9)!!.cwModulation)
    }

    @Test
    fun uplinkCaOnlyWhereAnScellSent() {
        // Qualcomm's helper doesn't report which SCells have an uplink; one that transmitted this window has one.
        fun stats(scell: String) = DiagStats.parse(
            JSONObject("""{"ms":1000,"carriers":[{"slot":0,"earfcn":2850,"pci":494,"state":2,"ul_mbps":3.1},$scell],"nr":[]}"""),
        )
        val sent = stats("""{"slot":1,"earfcn":100,"pci":477,"state":2,"ul_mbps":1.2,"ul_rbs":40}""")
        assertEquals(true, sent.ulCa)
        assertEquals(listOf(true, true), sent.caCarriers.map { it.goesUp })
        // An SCell that sent nothing may or may not have an uplink: unknown, so it is left out.
        val quiet = stats("""{"slot":1,"earfcn":6300,"pci":238,"state":2}""")
        assertNull(quiet.ulCa)
        assertEquals(listOf(true, false), quiet.caCarriers.map { it.goesUp })
        // Without an SCell there is nothing to aggregate.
        assertEquals(false, DiagStats.parse(JSONObject("""{"carriers":[{"slot":0,"earfcn":2850,"pci":494,"state":2}]}""")).ulCa)
    }

    @Test
    fun nrGrantsAreAWindowsRecordsASecondAndTheUplinkChannelIsTheConfigured() {
        val stats = DiagStats.parse(JSONObject("""{"ms":800,"carriers":[],"nr":[{"cc":0,"pcell":null,"pci":748,"arfcn":641760,
            "dl_arfcn":643666,"ul_arfcn":643666,"band":78,"tb":640,"ul_tb":200,"ssb":3,"ul_srs":13.15}]}"""))
        val leg = stats.nr.single()
        assertEquals(800.0, leg.dlGrants!!, 1e-9)
        assertEquals(250.0, leg.ulGrants!!, 1e-9)
        assertEquals(643666L, leg.ulArfcn)
        assertEquals(3, leg.ssb)
        assertEquals(13.15, leg.ulSrs!!, 1e-9)
        // No layer counts sent: none read.
        assertEquals(null, stats.nrLayers)
        assertEquals(null, stats.lteLayers)
        // Nothing scheduled or named: no grants and no uplink channel.
        val quiet = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":null,"pci":748,"arfcn":641760}]}""")).nr.single()
        assertEquals(null, quiet.dlGrants)
        assertEquals(null, quiet.ulGrants)
        assertEquals(null, quiet.ulArfcn)
    }

    @Test
    fun layerRatesComeAsTheHelperCountsThem() {
        val stats = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[{"slot":0,"earfcn":1300,"pci":429,"state":2}],
            "nr":[{"cc":0,"pcell":null,"pci":748,"arfcn":641760,"mbps_sched":180.5}],
            "layers":{"lte":[53.4,0.5,51.2,0.3,0.0,null],"nr":[171.2,0.01,167.9,null,218.8,null]}}"""))
        assertEquals(NrLayerRates(53.4, 0.5, 51.2, 0.3, 0.0, null), stats.lteLayers)
        assertEquals(NrLayerRates(171.2, 0.01, 167.9, null, 218.8, null, phyDown = 180.5), stats.nrLayers)
        // Without NR carriers NR rates are dropped (a leg that ended).
        val lteOnly = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"layers":{"lte":[1.0,null,null,null,null,null],"nr":[null,null,null,null,null,null]}}"""))
        assertEquals(null, lteOnly.nrLayers)
        assertEquals(1.0, lteOnly.lteLayers!!.macDown, 1e-9)
    }

    @Test
    fun nrCarrierPhyAndMacRatesAndTheUplinkLayers() {
        // An SA example: PHY 196.54 Mbps, BLER 4.8 % → MAC 187.16; 945 grants per second over 50.44 RBs.
        val stats = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],
            "nr":[{"cc":0,"pcell":true,"pci":470,"arfcn":154570,"tb":945,"mbps":187.16,"mbps_sched":196.54,"bler":4.8,"rbs":50.44,"ssb":3,"csinr":44.2}],
            "layers":{"lte":[null,null,null,null,null,null],"nr":[546.38,4.73,538.12,3.18,537.0,2.89]}}"""))
        val pcell = stats.nr.single()
        assertEquals(196.54, pcell.dlPhyMbps!!, 1e-9)
        assertEquals(187.16, pcell.dlMacMbps!!, 1e-9)
        assertEquals(945.0, pcell.dlGrants!!, 1e-9)
        assertEquals(3, pcell.ssb)
        assertEquals(44.2, pcell.csiSinr!!, 1e-9)
        // TP/PRB: PHY bits over grants and their RBs (4123.2).
        assertEquals(4123.2, pcell.dlPhyMbps!! * 1e6 / pcell.dlGrants!! / pcell.rbs!!, 1.0)
        assertEquals(NrLayerRates(546.38, 4.73, 538.12, 3.18, 537.0, 2.89, phyDown = 196.54), stats.nrLayers)
        // A helper without "mbps_sched" has only the one rate: no separate MAC rate.
        val old = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":1,"arfcn":1,"tb":10,"mbps":5.0}]}"""))
        assertEquals(5.0, old.nr.single().dlPhyMbps!!, 1e-9)
        assertEquals(null, old.nr.single().dlMacMbps)
    }

    @Test
    fun csiRsrpOnEveryCarrier() {
        val stats = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"nr":[
            {"cc":0,"pcell":true,"pci":517,"arfcn":431070,"rsrp":-84.1,"rsrp_last":-84.5,"ssb":3},
            {"cc":1,"pcell":false,"pci":711,"arfcn":154570,"rsrp":-63.0,"rsrp_last":-63.1,"ssb":3}]}"""))
        // The latest RSRP minus 3 dB, not the window mean; an SCell has its own.
        assertEquals(-87.5, stats.nr[0].csiRsrp!!, 1e-9)
        assertEquals(-66.1, stats.nr[1].csiRsrp!!, 1e-9)
        // Where the modem writes B975, the serving beam's own value instead.
        val beam = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":517,"arfcn":431070,"rsrp":-84.1,"rsrp_last":-84.5,"beam_rsrp":-85.25}]}"""))
        assertEquals(-88.25, beam.nr.single().csiRsrp!!, 1e-9)
        assertEquals(beam, DiagStats.parse(JSONObject(beam.toJson().toString())))
        // MediaTek's lines give a measured value per carrier.
        val measured = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"nr":[{"cc":1,"pcell":false,"pci":625,"arfcn":628800,"rsrp":-111,"csi_rsrp":-117}]}"""))
        assertEquals(-117.0, measured.nr.single().csiRsrp!!, 1e-9)
        // A log's statistics survive replay; helpers before efira-41 have no latest value.
        assertEquals(stats, DiagStats.parse(JSONObject(stats.toJson().toString())))
        assertEquals(null, DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":1,"arfcn":1,"rsrp":-84.1,"ssb":3}]}""")).nr.single().csiRsrp)
        // 3G transmit power survives replay too.
        val wcdma = DiagStats(
            windowMs = 1000, carriers = emptyList(),
            wcdma = DiagWcdma(
                txPower = -12.0, sir = 6.5, bler = 33.25, tpcDown = 93.75, rachMaxPreambles = 32, rachPowerOffset = -2, rachTxPower = 7.0, rachMaxTxPower = 24,
                powerControlAlgorithm = 1, tpcStepDb = 1,
            ),
        )
        assertEquals(wcdma, DiagStats.parse(JSONObject(wcdma.toJson().toString())))
    }

    @Test
    fun wcdmaHspaDcAndAnonymization() {
        val line = """{"ms":1000,"carriers":[],"wcdma":{"tx":-12.5,"sir":10.4,"bler":1.5,"tpc_dl":48.0,"tpc_ul":51.2,""" +
            """"rrc":"CELL_DCH","rssi":-85.8,"rssi_rx":[-85.8,-95.0],"rssi_c1":-83.1,""" +
            """"rach_max":20,"rach_offset":2,"rach_max_tx":24,"rach_tx":14,"rach_preambles":2,"rach_len":20,"rach_aich":1,""" +
            """"cell":{"dl":10687,"ul":9737,"psc":34,"cid":1048577,"lac":4098,"rac":3,"mcc":"424","mnc":"03"},""" +
            """"cells":[[10687,34,-91.2,-7.3,0],[10662,34,-86.4,-5.7,1],[10687,227,-110.0,-25.8,2]],""" +
            """"hsdpa":{"mbps":18.4,"mbps_sched":20.1,"bler":8.5,"ibler":11.2,"cqi":23.4,"codes":12.5,"mod":"64QAM","mods":[10,20,70],"cat":24,"qam64":true,"dc":true,"ack":82.0,"nack":8.0,"dtx":10.0,""" +
            """"cc":[{"i":0,"tb":50,"mbps":9.1,"mbps_sched":10.0,"bler":9.0,"cqi":23.0,"codes":12.0,"mod":"64QAM","mods":[5,10,35]},{"i":1,"tb":50,"mbps":9.3,"mbps_sched":10.1,"bler":8.0,"cqi":23.8,"codes":13.0,"mod":"64QAM","mods":[5,10,35]}]},""" +
            """"hsupa":{"mbps":2.4,"mbps_phy":2.65,"tti":2,"retx":9.5,"dtx":12.0,"etfci":42.5,"sg":22.0,"happy":88.0,"dpcch":-2.5,"ack":91.0,"nack":9.0,"sf":"2xSF2+2xSF4","mod":"16QAM"},""" +
            """"rlc_dl":17.9,"rlc_dl_err":0.4,"rlc_ul":2.2,"rlc_ul_retx":3.1}}"""
        val parsed = DiagStats.parse(JSONObject(line))
        val w = parsed.wcdma!!
        assertEquals("CELL_DCH", w.rrcState)
        assertEquals(-12.5, w.txPower!!, 1e-9)
        assertEquals(51.2, w.tpcUp!!, 1e-9)
        assertEquals(-85.8, w.rssi!!, 1e-9)
        assertEquals(listOf(-85.8, -95.0), w.rssiRx)
        assertEquals(-83.1, w.rssiSecondary!!, 1e-9)
        assertEquals(2, w.rachPreambles)
        assertEquals(20, w.rachMessageLength)
        assertEquals(1, w.rachAichStatus)
        assertEquals(1048577L, w.cell!!.cellId)
        assertEquals(3, w.cells.size)
        assertEquals(true, w.hsdpa!!.dualCarrier)
        assertEquals(true, w.hsdpa!!.qam64)
        assertEquals(24, w.hsdpa!!.category)
        assertEquals(2, w.hsdpa!!.carriers.size)
        assertEquals(18.4, w.hsdpa!!.mbps!!, 1e-9)
        assertEquals(10.1, w.hsdpa!!.carriers[1].mbpsScheduled!!, 1e-9)
        assertEquals("2xSF2+2xSF4", w.hsupa!!.spreadingFactor)
        assertEquals("16QAM", w.hsupa!!.modulation)
        assertEquals(17.9, w.rlcDownMbps!!, 1e-9)
        // Anonymized JSON masks PSCs in cells and strips serving cellId/LAC/RAC.
        val maskedJson = parsed.toJson { _, psc -> psc + 100 }
        val back = DiagStats.parse(JSONObject(maskedJson.toString()))
        assertEquals(null, back.wcdma!!.cell)
        assertEquals(listOf(134, 134, 327), back.wcdma!!.cells.map { it.psc })
        assertEquals(w.hsdpa, back.wcdma!!.hsdpa)
        assertEquals(w.hsupa, back.wcdma!!.hsupa)
    }

    @Test
    fun hsdpaWithoutRatesIsNoZero() {
        // A modem that says only that DC-HSDPA is on: no rate is read as 0.
        val stats = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"wcdma":{"hsdpa":{"dc":true,"cc":[{"i":0}]}}}"""))
        val h = stats.wcdma!!.hsdpa!!
        assertEquals(true, h.dualCarrier)
        assertNull(h.mbps)
        assertNull(h.mbpsScheduled)
        assertNull(h.carriers.single().mbps)
        assertNull(h.carriers.single().mbpsScheduled)
        // Written to a log and read back, still none.
        assertEquals(h, DiagStats.parse(JSONObject(stats.toJson().toString())).wcdma!!.hsdpa)
        // A rate without a scheduled one stands for both.
        val one = DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"wcdma":{"hsdpa":{"mbps":18.4,"cc":[{"i":0,"mbps":9.1}]}}}""")).wcdma!!.hsdpa!!
        assertEquals(18.4, one.mbpsScheduled!!, 1e-9)
        assertEquals(9.1, one.carriers.single().mbpsScheduled!!, 1e-9)
    }

    @Test
    fun gprsFromTheAirInterfaceSummaryAndTheTbfs() {
        val stats = DiagStats.parse(JSONObject(
            """{"ms":250,"carriers":[],"gprs":{"dl_ts":4,"ul_ts":1,"rx":-74,"tx":27,"ta":2,"dl_kbps":518.62,"ul_kbps":13.68,""" +
                """"dl_blocks":393.0,"ul_blocks":13.5,"rlc_retx":30.0,"llc_retx":0.00,"llc_bler":null,"ul_cs":12,""" +
                """"dl_tbf":[5,15,1,512],"ul_tbf":[4,2,1,192]}}""",
        ))
        val gprs = stats.gprs!!
        assertEquals(4, gprs.dlTimeslots)
        assertEquals(-74, gprs.rxDbm)
        assertEquals(27, gprs.txDbm)
        assertEquals(518.62, gprs.dlKbps!!, 0.001)
        assertEquals(393.0, gprs.dlBlocks!!, 0.001)
        assertEquals(30.0, gprs.rlcRetx!!, 0.001)
        assertEquals(null, gprs.llcBler)
        assertEquals(12, gprs.ulCodingScheme)
        assertEquals(GprsTbf(5, 15, true, 512), gprs.dlTbf)
        assertEquals(GprsTbf(4, 2, true, 192), gprs.ulTbf)
        // 0x0F: TS 4–7; 0x02: TS 6.
        assertEquals(listOf(4, 5, 6, 7), gprs.dlTbf!!.timeslotList)
        assertEquals(listOf(6), gprs.ulTbf!!.timeslotList)
        assertEquals(null, DiagStats.parse(JSONObject("""{"carriers":[]}""")).gprs)
    }

    @Test
    fun gsmInACall() {
        // From an X52 on Telekom.de: TCH/F on TS 0, ARFCN 57, AMR-WB (mode 0x82), A5/4, TxLev 5, TA 1.
        val stats = DiagStats.parse(JSONObject(
            """{"ms":250,"carriers":[],"gsm":{"ci":17.4,"ded":{"type":0,"sub":-1,"tn":0,"tsc":1,"hop":0,"maio":0,"hsn":0,""" +
                """"arfcn":57,"freqs":1,"cipher":3,"mode":130,"dtx":0,"txlev":5,"ta":1,"rlt":24,"rxlev":[38,38],"rxqual":[0,1]}}}""",
        ))
        val gsm = stats.gsm!!
        assertEquals(17.4, gsm.ci!!, 0.001)
        val channel = gsm.dedicated!!
        assertEquals(0, channel.type)
        assertEquals(null, channel.subchannel)
        assertEquals(57, channel.arfcn)
        assertEquals(3, channel.cipher)
        assertEquals(0x82, channel.mode)
        assertEquals(false, channel.hopping)
        assertEquals(5, channel.txLevel)
        assertEquals(24, channel.radioLinkCounter)
        assertEquals(38, channel.rxLevSub)
        assertEquals(1, channel.rxQualSub)
        // Idle: C/I only; ciphering off.
        val idle = DiagStats.parse(JSONObject("""{"carriers":[],"gsm":{"ci":20.0}}""")).gsm!!
        assertEquals(null, idle.dedicated)
        assertEquals(null, DiagStats.parse(JSONObject("""{"carriers":[],"gsm":{"ded":{"type":3,"sub":4,"cipher":-1}}}""")).gsm!!.dedicated!!.cipher)
    }

    @Test
    fun gsmReselectionTimeslotsAndSpeech() {
        // From an X52 on Telekom.de: C1 = RxLev − 4 (RXLEV_ACCESS_MIN), EDGE on TS 4–7, AMR-WB DL at 12.65
        // (mode 8 + 2) and UL on the first mode of set 0x07 (6.60).
        val stats = DiagStats.parse(JSONObject(
            """{"carriers":[],"gprs":{"dl_ts":4,"ul_ts":1,"rx":-75,"tx":27,"ta":1,"dl_cs":12,"dl_rlc_kbps":176.4},""" +
                """"gsm":{"v":1,"resel":[[74,24,20,20],[71,23,19,19],[62,15,11,11]],""" +
                """"chans":[[74,4,-76.9,29.3],[74,5,-77.1,null]],"speech":{"ch":27,"dl":10,"ul":0,"acs":[7,7],"q":0}}}""",
        ))
        val gsm = stats.gsm!!
        // No "ci" from a helper before efira-95 in packet transfer: the timeslots' C/I.
        assertEquals(29.3, gsm.ci!!, 0.001)
        assertEquals(null, gsm.dedicated)
        assertEquals(GsmReselection(74, 24, 20, 20), gsm.reselection.first())
        assertEquals(3, gsm.reselection.size)
        assertEquals(GsmTimeslotChannel(74, 4, -76.9, 29.3), gsm.channels[0])
        assertEquals(null, gsm.channels[1].ci)
        assertEquals(GsmSpeech(27, 10, 0, 7, 7, 0), gsm.speech)
        assertEquals(12, stats.gprs!!.dlCodingScheme)
        assertEquals(176.4, stats.gprs!!.dlRlcKbps!!, 0.001)
    }

    @Test
    fun gsmCiInPacketTransfer() {
        // From an SM8250 on an EDGE network (efira-85): 0x506C stopped, the TBF's timeslots carry C/I; TS 2 was silent
        // in the window and stays out of the mean.
        fun ci(gsm: String) = DiagStats.parse(JSONObject("""{"carriers":[],"gsm":$gsm}""")).gsm!!.ci
        assertEquals(17.567, ci("""{"v":1,"chans":[[96,1,-77.8,17.3],[96,2,-104.7,-0.1],[96,3,-74.8,17.8],[26,4,-75.1,17.6]]}""")!!, 0.001)
        assertEquals(19.2, ci("""{"v":1,"ci":19.2,"chans":[[92,0,-79.9,19.2],[26,3,-76.2,17.9]]}""")!!, 0.001)
        assertEquals(null, ci("""{"v":1,"chans":[[26,3,-76.2,null]]}"""))
        assertEquals(null, ci("""{"v":1,"resel":[[92,30,27,27]]}"""))
    }

    @Test
    fun gsmHoppingTimeslots() {
        // EDGE hopping over 26 and 96 (efira-96): the hopping rows carry their frequencies, the others none.
        val stats = DiagStats.parse(JSONObject(
            """{"carriers":[],"gsm":{"v":1,"ci":19.8,"chans":[[26,4,-84.2,19.8],[96,5,-83.5,19.8],[26,6,-83.3,19.7]],""" +
                """"chan_hops":[[26,96],null,[26,96]]}}""",
        ))
        val channels = stats.gsm!!.channels
        assertEquals(listOf(listOf(26, 96), null, listOf(26, 96)), channels.map { it.hopping })
        assertEquals(GsmTimeslotChannel(96, 5, -83.5, 19.8), channels[1])
        assertEquals(stats, DiagStats.parse(JSONObject(stats.toJson().toString())))
        // Without "chan_hops" (helpers before efira-96) no row hops.
        val plain = DiagStats.parse(JSONObject("""{"carriers":[],"gsm":{"v":1,"chans":[[26,4,-84.2,19.8]]}}"""))
        assertEquals(null, plain.gsm!!.channels.single().hopping)
        assertEquals(false, plain.toJson().getJSONObject("gsm").has("chan_hops"))
    }

    @Test
    fun gsmFrequenciesOfAHoppingChannel() {
        // efira-97 on the EDGE packets: 26 and 96 on TS 6 and 7 (mask 192), TS 5 silent and left out.
        val stats = DiagStats.parse(JSONObject(
            """{"carriers":[],"gsm":{"v":1,"ci":19.1,"chans":[[26,6,-73.8,18.7],[26,7,-73.7,19.5]],"chan_hops":[[26,96],[26,96]],""" +
                """"freqs":[[26,192,-72.2,18.5],[96,192,-74.5,null]]}}""",
        ))
        assertEquals(listOf(GsmFrequency(26, 192, -72.2, 18.5), GsmFrequency(96, 192, -74.5, null)), stats.gsm!!.frequencies)
        assertEquals(stats, DiagStats.parse(JSONObject(stats.toJson().toString())))
        assertEquals(emptyList<GsmFrequency>(), DiagStats.parse(JSONObject("""{"carriers":[],"gsm":{"v":1,"ci":19.1}}""")).gsm!!.frequencies)
    }

    @Test
    fun saUplinkMatrix() {
        // An SA UL matrix on a Qualcomm phone (n78 80 MHz + n28 10 MHz, both transmitting): 9 dB power headroom on
        // the PCell, TP/PRB/TTI 1909.8 and 1934.7 bits (RBs rounded here), grant-weighted UL RBs 108.
        fun nr(cc: Int, pcell: Boolean, ulPower: Double?, phy: Double?, grants: Double?, rbs: Double?, dlRbs: Double? = null, dlGrants: Double? = null) =
            DiagNrCarrier(
                cc = cc, pcell = pcell, pci = 1, arfcn = 650000L, dlArfcn = null, band = null, bandwidthMhz = null, scsKhz = null, maxLayers = null,
                rsrp = null, rsrq = null, sinr = null, cqi = null, ri = null, transportBlocks = 0, mbps = 0.0, ulMbps = phy,
                bler = null, mcs = null, rbs = dlRbs, layers = null, modulation = null, rxAntennas = null,
                ulRbs = rbs, ulPower = ulPower, ulGrants = grants, ulPhyMbps = phy, dlGrants = dlGrants,
            )
        val pcell = nr(0, true, ulPower = 17.0, phy = 154.16, grants = 397.0, rbs = 203.0, dlRbs = 200.0, dlGrants = 1000.0)
        val scell = nr(1, false, ulPower = 12.3, phy = 38.13, grants = 531.0, rbs = 37.0, dlRbs = 50.0, dlGrants = 600.0)
        assertEquals(9.0, pcell.ulPowerHeadroom!!, 1e-9)
        // FR2's limits are radiated power: none from PUSCH power, only the phone's own report.
        val fr2 = scell.copy(band = 257, ulPowerLimit = 3.0)
        assertNull(fr2.ulPowerHeadroom)
        assertEquals(5.0, fr2.copy(ulHeadroom = 5.0).ulPowerHeadroom!!, 1e-9)
        assertEquals(1912.87, pcell.ulTpPrb!!, 0.01)
        assertEquals(1940.75, scell.ulTpPrb!!, 0.01)
        assertEquals(108.02, nrGrantRbs(listOf(pcell, scell), uplink = true)!!, 0.01)
        // Downlink likewise, weighted by assignments: (200 × 1000 + 50 × 600) ÷ 1600.
        assertEquals(143.75, nrGrantRbs(listOf(pcell, scell), uplink = false)!!, 1e-9)
        // Nothing sent: no headroom, no bits per block, no RBs; RBs without grants: their plain mean.
        val idle = nr(0, true, ulPower = null, phy = null, grants = null, rbs = null)
        assertNull(idle.ulPowerHeadroom)
        assertNull(idle.ulTpPrb)
        assertNull(nrGrantRbs(listOf(idle), uplink = true))
        assertNull(nr(0, true, ulPower = 20.0, phy = 10.0, grants = 0.0, rbs = 20.0).ulTpPrb)
        assertEquals(30.0, nrGrantRbs(listOf(nr(0, true, null, null, null, 20.0), nr(1, false, null, null, null, 40.0)), uplink = true)!!, 1e-9)
    }

    @Test
    fun theLastPreamblePowerAndTheRrcState() {
        // As the helper reports them on an X105: B825's RRC state, B884's preamble power.
        val stats = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[],"nr_rrc":"CONNECTED","nr_prach":24.7}"""))
        assertEquals("CONNECTED", stats.nrRrcState)
        assertEquals(24.7, stats.nrPrachPower!!, 1e-9)
        // Same after a log round trip; a helper reporting neither gives none.
        val back = DiagStats.parse(JSONObject(stats.toJson().toString()))
        assertEquals(24.7, back.nrPrachPower!!, 1e-9)
        assertEquals("CONNECTED", back.nrRrcState)
        assertNull(DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[]}""")).nrPrachPower)
    }

    /** The phone's DCIs by aggregation level and format, and connected-mode DRX (efira-131), as an X85's logs gave them. */
    @Test
    fun theDciCountsAndDrx() {
        val stats = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[
            {"cc":0,"pcell":true,"pci":610,"arfcn":628800,"tb":88,"sinr_rx":[24.5,22.1,null,20],"csinr_rx":[26,25,24,23.5],"al":[90,5,2,1,0],"dci":[0,10,1,87]},
            {"cc":1,"pcell":false,"pci":242,"arfcn":372750,"tb":0,"al":[0,0,0,0,0],"dci":[0,0,0,0]}],
            "drx":{"active":false,"awake":67.1,"t":{"on":10,"idle":200,"long":80,"rtx_dl":8,"rtx_ul":16}}}"""))
        val drx = DebugDrx(active = false, awake = 67.1, onDurationMs = 10.0, inactivityMs = 200, longCycleMs = 80, retransmissionDown = 8, retransmissionUp = 16)
        for (read in listOf(stats, DiagStats.parse(JSONObject(stats.toJson().toString())))) {
            assertEquals(listOf(90, 5, 2, 1, 0), read.nr[0].dciLevels)
            assertEquals(listOf(0, 10, 1, 87), read.nr[0].dciFormats)
            // A second without a DCI: the rows stay, with dashes.
            assertEquals(listOf(0, 0, 0, 0, 0), read.nr[1].dciLevels)
            assertEquals(drx, read.drx)
            // Not MediaTek's details: their rows stay away.
            assertNull(read.debug)
        }
        val older = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pci":610,"arfcn":628800,"tb":1}]}"""))
        assertNull(older.nr.single().dciLevels)
        assertNull(older.drx)
    }

    /**
     * NR-DC (efira-70): SCG carriers are marked and the helper's logs are per subscription; both survive a log round
     * trip, anonymized too (they name no cell).
     */
    @Test
    fun theSecondaryGroupAndTheSubscriptionsComeBack() {
        val stats = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[
            {"cc":0,"pcell":true,"pci":522,"arfcn":647328,"band":77,"bw":100,"scs":30},
            {"cc":1,"pcell":false,"pci":955,"arfcn":2074267,"band":261,"bw":100,"scs":120,"scg":true}],
            "subs":[0,51200,12,3],"sub_logs":[[3,"B97F",2],[2,"B887",1]]}"""))
        assertEquals(listOf(false, true), stats.nr.map { it.scg })
        assertEquals(DiagSubscriptions(listOf(0L, 51200L, 12L, 3L), listOf(DiagSubscriptions.Logs(3, "B97F", 2), DiagSubscriptions.Logs(2, "B887", 1))), stats.subscriptions)
        assertEquals(stats, DiagStats.parse(JSONObject(stats.toJson().toString())))
        assertEquals(stats, DiagStats.parse(JSONObject(stats.toJson { _, pci -> pci + 1 }.toString())).let { back -> back.copy(nr = back.nr.map { it.copy(pci = it.pci - 1) }) })
        // Older helpers report none.
        assertNull(DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[]}""")).subscriptions)
    }

    /**
     * A call's RTCP round trip and header compression rate (efira-71): as the helper writes them and after a log round
     * trip, anonymized too (they name nothing). Latency is half the round trip.
     */
    @Test
    fun theCallsRoundTripAndRohcComeBack() {
        val stats = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"rtt":85,"rohc":[6.7,null]}"""))
        assertEquals(com.efira.app.modem.CallLink(85, 6.7, null), stats.callLink)
        assertEquals(42, stats.callLink!!.latencyMs)
        assertEquals(stats, DiagStats.parse(JSONObject(stats.toJson().toString())))
        // RoHC only (no RTCP round trip in the call), and neither.
        assertEquals(com.efira.app.modem.CallLink(null, null, 5.0), DiagStats.parse(JSONObject("""{"carriers":[],"rohc":[null,5.0]}""")).callLink)
        assertNull(DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[]}""")).callLink)
    }

    /** The RAT the modem tagged the call's RTP with (efira-81, 0x1568): 2 is WLAN, a call over Wi-Fi. */
    @Test
    fun theCallsAccessComesBack() {
        val stats = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"rtt":40,"rtp_rat":2}"""))
        assertEquals(com.efira.app.modem.CallLink(40, null, null, com.efira.app.modem.ImsVoice.WIFI), stats.callLink)
        assertEquals(stats, DiagStats.parse(JSONObject(stats.toJson().toString())))
        assertEquals(com.efira.app.modem.ImsVoice.NR, DiagStats.parse(JSONObject("""{"carriers":[],"rtp_rat":3}""")).callLink?.access)
        // A number the modem does not use names nothing.
        assertNull(DiagStats.parse(JSONObject("""{"carriers":[],"rtp_rat":7}""")).callLink)
    }

    /** 5G-A 6Rx NR carrier (efira-112, 0xB97F 3.3 + 0xB887): six receiver chains survive parsing and log round trip. */
    @Test
    fun sixReceiveChainsOnNrComeBack() {
        val stats = DiagStats.parse(JSONObject(
            """{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":651,"arfcn":641760,"band":78,"bw":90,"scs":30,""" +
                """"rsrp":-103.50,"sinr":12.50,"rsrp_rx":[-106.50,-107.50,-108.50,-109.50,null,-111.50],""" +
                """"sinr_rx":[7.50,8.50,9.50,10.50,null,12.50],"rx":6}]}""",
        ))
        val nr = stats.nr.single()
        assertEquals(6, nr.rxAntennas)
        assertEquals(listOf(-106.5, -107.5, -108.5, -109.5, null, -111.5), nr.rsrpRx)
        assertEquals(listOf(7.5, 8.5, 9.5, 10.5, null, 12.5), nr.sinrRx)
        assertEquals(stats, DiagStats.parse(JSONObject(stats.toJson().toString())))
    }
}
