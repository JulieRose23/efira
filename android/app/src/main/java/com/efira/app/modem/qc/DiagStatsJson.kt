package com.efira.app.modem.qc

import com.efira.app.modem.Rat
import com.efira.app.modem.RtpStream
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToLong

/**
 * Serializes the statistics in the form [DiagStats.parse] reads back, rounded to 0.001. `exact` marks every figure as
 * explicit, where the helper's JSON leaves some to be derived. Only fields listed here are written, so a new field
 * stays out of anonymous logs ([com.efira.app.modem.log.AnonymousLog]) until added. [code] maps a cell's PCI to its
 * stand-in.
 * Never written: an RTP stream's SSRC, a vocoder VSID, a GSM channel's training sequence (the last digit of the BSIC),
 * GSM cell ID / LAC, and NR NTN cell ID.
 */
internal fun DiagStats.toJson(code: (Rat, Int) -> Int = { _, pci -> pci }): JSONObject {
    val out = JSONObject().put("exact", 1).put("ms", windowMs)
    out.put("carriers", JSONArray().also { list -> for (carrier in carriers) list.put(json(carrier, code)) })
    if (nr.isNotEmpty()) out.put("nr", JSONArray().also { list -> for (carrier in nr) list.put(json(carrier, code)) })
    out.int("lte_ta", lteTimingAdvance).int("nr_ta", nrTimingAdvance)
    val layers = JSONObject()
    val physical = JSONObject()
    for ((key, rates) in listOf("nr" to nrLayers, "lte" to lteLayers)) {
        rates ?: continue
        layers.put(key, numbers(listOf(rates.macDown, rates.macUp, rates.rlcDown, rates.rlcUp, rates.pdcpDown, rates.pdcpUp)))
        physical.number(key, rates.phyDown)
    }
    if (layers.length() > 0) out.put("layers", layers).put("phy_down", physical)
    nrNeighbours?.let { beams ->
        out.put("nr_nb", JSONArray().also { list -> for (b in beams) list.put(JSONArray().put(b.arfcn).put(code(Rat.NR, b.pci)).put(b.beam ?: JSONObject.NULL).put(round(b.rsrp)).put(round(b.rsrq)).also { a -> b.sinr?.let { a.put(round(it)) } }) })
    }
    if (lteNeighbours.isNotEmpty()) {
        out.put("lte_nb", JSONArray().also { list ->
            for (n in lteNeighbours) list.put(JSONArray().put(n.earfcn).put(code(Rat.LTE, n.pci)).put(round(n.rsrp)).put(orNull(n.rsrq)).put(orNull(n.sinr)))
        })
    }
    rtpDown?.let { out.put("rtp_down", json(it)) }
    rtpUp?.let { out.put("rtp_up", json(it)) }
    speech?.let { out.put("speech", JSONArray().put(it.down ?: JSONObject.NULL).put(it.up ?: JSONObject.NULL)) }
    callLink?.let { link ->
        link.roundTripMs?.let { out.put("rtt", it) }
        com.efira.app.modem.CallLink.ratOf(link.access)?.let { out.put("rtp_rat", it) }
        link.outgoing?.let { out.put("call_out", if (it) 1 else 0) }
        if (link.rohcDown != null || link.rohcUp != null) out.put("rohc", JSONArray().put(link.rohcDown?.let(::round) ?: JSONObject.NULL).put(link.rohcUp?.let(::round) ?: JSONObject.NULL))
    }
    out.text("nr_rrc", nrRrcState)
    out.text("lte_rrc", lteRrcState)
    nrPrachPower?.let { out.put("nr_prach", round(it)) }
    debug?.let { out.put("dbg", it.toJson()) }
    drx?.let { out.put("drx", it.toJson()) }
    gprs?.let { out.put("gprs", json(it)) }
    gsm?.let { out.put("gsm", json(it)) }
    wcdma?.let { out.put("wcdma", json(it, code)) }
    nbiot?.let { out.put("nbiot", json(it, code)) }
    cdma?.let { out.put("cdma", json(it, code)) }
    evdo?.let { out.put("evdo", json(it, code)) }
    if (nrRatesByCarrier) out.put("nr_by_cc", true)
    if (nrDownByCarrier) out.put("nr_down_by_cc", true)
    if (nrUpByCarrier) out.put("nr_up_by_cc", true)
    if (lteUpPartial) out.put("lte_ul_part", true)
    if (!ratesMeasured) out.put("no_rates", 1)
    totals?.orNone()?.let { t -> out.put("totals", numbers(listOf(t.lteDown, t.lteUp, t.nrDown, t.nrUp, t.lteTxPower, t.nrTxPower))) }
    subscriptions?.let { subs ->
        out.put("subs", JSONArray(subs.counts))
        if (subs.logs.isNotEmpty()) out.put("sub_logs", JSONArray().also { list -> for (l in subs.logs) list.put(JSONArray().put(l.subscription).put(l.code).put(l.count)) })
    }
    rtpLoss?.let { l ->
        out.put("rtp_loss", JSONObject().put("lost", l.lost).int("codec", l.codec).int("type", l.type).long("frames", l.frames).long("total_lost", l.totalLost).long("total_pkts", l.totalPkts))
    }
    vocoder?.let { v ->
        out.put("vocoder", JSONObject().put("frames", v.frames).long("media_id", v.mediaId).int("frame_hdr", v.frameHdr).long("umts_frames", v.umtsFrames).long("umts_bfi", v.umtsBfi).int("rate", v.rate))
    }
    nas?.let { n ->
        out.put("nas", JSONObject().int("emm", n.emm).int("emm_sub", n.emmSub).int("cm_srv", n.cmSrv).int("cm_dom", n.cmDom))
    }
    esmBearer?.let { e ->
        out.put("esm", JSONObject().put("type", e.contextType).put("bid", e.bearerId).put("st", e.state).put("rbid", e.rbId).int("qci", e.qci))
    }
    return out
}

private fun json(c: DiagCarrier, code: (Rat, Int) -> Int): JSONObject = JSONObject().put("slot", c.slot)
    .long("earfcn", c.earfcn).int("pci", c.pci?.let { code(Rat.LTE, it) }).int("band", c.band).number("bw", c.bandwidthMhz).int("state", c.state)
    .number("rsrp", c.rsrp).number("rsrq", c.rsrq).number("sinr", c.sinr)
    .put("tb", c.transportBlocks).number("mbps_sched", c.mbps).number("ul_mbps", c.ulMbps)
    .number("bler", c.bler).number("mcs", c.mcs).number("rbs", c.rbs).text("mod", c.modulation)
    .int("rank", c.rank).int("tm", c.transmissionMode).int("tx", c.txAntennas).int("rx", c.rxAntennas).number("layers", c.layers)
    .numbers("rsrp_rx", c.rsrpRx).numbers("rsrq_rx", c.rsrqRx).numbers("sinr_rx", c.sinrRx)
    .number("ul_rbs", c.ulRbs).number("ul_mcs", c.ulMcs).text("ul_mod", c.ulModulation).number("ul_pwr", c.ulPower)
    .number("ul_pucch", c.ulPucch).number("ul_bler", c.ulBler)
    .counts("mods", c.mods).counts("ul_mods", c.ulMods).counts("ranks", c.ranks)
    .number("cqi0", c.cqi0).number("cqi1", c.cqi1).int("pmi", c.pmi).int("ri", c.reportedRank).counts("cp", c.prefixes)
    .apply { c.ulExtendedPrefix?.let { put("ul_ecp", it) } }
    .numbers("mbps_cw", c.cwMbps).numbers("mcs_cw", c.cwMcs)
    .apply { c.cwModulation?.let { words -> put("mod_cw", JSONArray().also { list -> for (word in words) list.put(word ?: JSONObject.NULL) }) } }
    .counts("ft", c.frameTiming).int("ul_hop", c.ulHopping).int("ul_ant", c.ulAntennas)
    .apply { c.ulConfigured?.let { put("ul_conf", it) } }
    .long("ul_earfcn", c.ulEarfcn).number("pathloss", c.pathloss).number("rs_pwr", c.rsPower)
    .text("ce_mode", c.ceMode).number("dl_rep", c.dlRepetitions).int("nb_idx", c.narrowband)

private fun json(c: DiagNrCarrier, code: (Rat, Int) -> Int): JSONObject = JSONObject().put("cc", c.cc)
    .apply { c.pcell?.let { put("pcell", it) } }
    .put("pci", code(Rat.NR, c.pci)).put("arfcn", c.arfcn).long("dl_arfcn", c.dlArfcn).int("band", c.band).int("bw", c.bandwidthMhz)
    .int("scs", c.scsKhz).int("max_layers", c.maxLayers)
    .number("rsrp", c.rsrp).number("rsrq", c.rsrq).number("sinr", c.sinr).int("cqi", c.cqi).int("ri", c.ri)
    .put("tb", c.transportBlocks).number("mbps_sched", c.mbps).number("ul_mbps", c.ulMbps)
    .number("bler", c.bler).number("mcs", c.mcs).number("rbs", c.rbs).number("layers", c.layers).text("mod", c.modulation).int("rx", c.rxAntennas)
    .number("bsinr", c.beamSinr).number("csinr", c.csiSinr).int("csi_ports", c.csiPorts).int("bwp", c.bwp)
    .numbers("rsrp_rx", c.rsrpRx).numbers("sinr_rx", c.sinrRx).numbers("csinr_rx", c.csiSinrRx)
    .number("rssi", c.rssi).numbers("rssi_rx", c.rssiRx)
    .number("ul_rbs", c.ulRbs).number("ul_mcs", c.ulMcs).text("ul_mod", c.ulModulation).number("ul_layers", c.ulLayers)
    .text("ul_tx_mode", c.ulTxMode).number("ul_pwr", c.ulPower).number("ul_pucch", c.ulPucch).number("ul_bler", c.ulBler)
    .counts("mods", c.mods).counts("ul_mods", c.ulMods).long("ul_arfcn", c.ulArfcn).number("ul_srs", c.ulSrs)
    .apply { c.ulConfigured?.let { put("ul_conf", it) } }
    .number("dl_gr", c.dlGrants).number("ul_gr", c.ulGrants).int("ssb", c.ssb).number("csi_rsrp", c.csiRsrp)
    .counts("al", c.dciLevels?.map(Int::toLong)).counts("dci", c.dciFormats?.map(Int::toLong))
    .number("ul_mac", c.ulMacMbps).number("ul_phy", c.ulPhyMbps).number("dl_phy", c.dlPhyMbps).number("mbps", c.dlMacMbps).number("ul_phr", c.ulHeadroom)
    .apply { if (c.scg) put("scg", true); if (c.pscell) put("pscell", true) }

private fun json(r: RtpStream): JSONArray = JSONArray().put(r.spanMs).put(r.packets).put(r.bytes ?: JSONObject.NULL).put(r.lost).put(r.payloadBytes).put(r.payloadType)
    .put(round(r.jitterMs)).put(r.clockHz).put(r.total ?: JSONObject.NULL).put(r.totalLost).put(r.modemDropped ?: JSONObject.NULL).put(r.modemLate ?: JSONObject.NULL)

private fun json(g: DiagGprs): JSONObject = JSONObject().put("dl_ts", g.dlTimeslots).put("ul_ts", g.ulTimeslots).put("rx", g.rxDbm).int("tx", g.txDbm)
    .int("ta", g.timingAdvance).number("dl_kbps", g.dlKbps).number("ul_kbps", g.ulKbps).number("dl_blocks", g.dlBlocks).number("ul_blocks", g.ulBlocks)
    .number("rlc_retx", g.rlcRetx).number("llc_retx", g.llcRetx).number("llc_bler", g.llcBler).int("ul_cs", g.ulCodingScheme)
    .apply {
        for ((key, tbf) in listOf("dl_tbf" to g.dlTbf, "ul_tbf" to g.ulTbf)) {
            tbf?.let { put(key, JSONArray().put(it.tfi ?: -1).put(it.timeslots).put(if (it.egprs) 1 else 0).put(it.window ?: 0)) }
        }
    }
    .int("dl_cs", g.dlCodingScheme).number("dl_rlc_kbps", g.dlRlcKbps).number("ul_rlc_kbps", g.ulRlcKbps)
    .int("egprs_c", g.egprsCValue).int("gmsk_bep", g.gmskMeanBep).int("psk8_bep", g.psk8MeanBep)
    .int("gmsk_cv_bep", g.gmskCvBep).int("psk8_cv_bep", g.psk8CvBep)

private fun json(g: DiagGsm): JSONObject = JSONObject().number("ci", g.ci).int("tx", g.txDbm).int("ta", g.timingAdvance)
    .int("dsc", g.dsc).int("bcch_arfcn", g.bcchArfcn).int("ba", g.baCount).int("surround", g.surroundCount).apply {
    g.dedicated?.let { d ->
        val channel = JSONObject().int("type", d.type).int("sub", d.subchannel).int("tn", d.timeslot).int("hop", d.hopping?.let { if (it) 1 else 0 })
            .int("maio", d.maio).int("hsn", d.hsn).int("arfcn", d.arfcn).int("freqs", d.frequencies).int("cipher", d.cipher).int("mode", d.mode)
            .int("dtx", d.dtx?.let { if (it) 1 else 0 }).int("txlev", d.txLevel).int("ta", d.timingAdvance).int("rlt", d.radioLinkCounter).int("rlt_max", d.radioLinkMax)
        if (d.rxLevFull != null && d.rxLevSub != null) channel.put("rxlev", JSONArray().put(d.rxLevFull).put(d.rxLevSub))
        if (d.rxQualFull != null && d.rxQualSub != null) channel.put("rxqual", JSONArray().put(d.rxQualFull).put(d.rxQualSub))
        put("ded", channel)
    }
    g.selection?.let { put("select", JSONArray().put(it.hysteresisDb).put(it.rxLevAccessMin).put(it.neci?.let { on -> if (on) 1 else 0 } ?: JSONObject.NULL).put(it.radioLinkTimeout ?: JSONObject.NULL)) }
    if (g.reselection.isNotEmpty()) put("resel", JSONArray().also { list -> for (r in g.reselection) list.put(JSONArray().put(r.arfcn).put(r.rxLev).put(r.c1).put(r.c2)) })
    if (g.channels.isNotEmpty()) put("chans", JSONArray().also { list -> for (c in g.channels) list.put(JSONArray().put(c.arfcn).put(c.timeslot).put(round(c.rxDbm)).put(orNull(c.ci))) })
    if (g.channels.any { it.hopping != null }) put("chan_hops", JSONArray().also { list -> for (c in g.channels) list.put(c.hopping?.let { JSONArray(it) } ?: JSONObject.NULL) })
    if (g.frequencies.isNotEmpty()) put("freqs", JSONArray().also { list -> for (f in g.frequencies) list.put(JSONArray().put(f.arfcn).put(f.timeslots).put(round(f.rxDbm)).put(orNull(f.ci))) })
    g.speech?.let { s ->
        put("speech", JSONObject().put("ch", s.channel).int("dl", s.dlMode).int("ul", s.ulIndex).int("q", s.quality).put("acs", JSONArray().put(s.acsDl ?: 0).put(s.acsUl ?: 0)))
    }
}

private fun json(w: DiagWcdma, code: (Rat, Int) -> Int): JSONObject = JSONObject()
    .number("tx", w.txPower).number("sir", w.sir).number("bler", w.bler)
    .number("tpc_dl", w.tpcDown).number("tpc_ul", w.tpcUp)
    .int("rach_max", w.rachMaxPreambles).int("rach_offset", w.rachPowerOffset)
    .number("rach_tx", w.rachTxPower).int("rach_max_tx", w.rachMaxTxPower)
    .int("rach_preambles", w.rachPreambles).int("rach_len", w.rachMessageLength).int("rach_aich", w.rachAichStatus)
    .text("rrc", w.rrcState).int("pca", w.powerControlAlgorithm).int("tpc_step", w.tpcStepDb).number("rssi", w.rssi).numbers("rssi_rx", w.rssiRx).number("rssi_c1", w.rssiSecondary)
    .number("rlc_dl", w.rlcDownMbps).number("rlc_dl_err", w.rlcDownError)
    .number("rlc_ul", w.rlcUpMbps).number("rlc_ul_retx", w.rlcUpRetx)
    .apply {
        // cell (0x4127 cellId/LAC/RAC) is omitted here: RadioCell carries the masked serving identity.
        if (w.cells.isNotEmpty()) {
            put("cells", JSONArray().also { list ->
                for (c in w.cells) list.put(JSONArray().put(c.uarfcn).put(code(Rat.WCDMA, c.psc)).put(orNull(c.rscp)).put(orNull(c.ecio)).put(c.set))
            })
        }
        w.hsdpa?.let { h ->
            put(
                "hsdpa",
                JSONObject().number("mbps", h.mbps).number("mbps_sched", h.mbpsScheduled)
                    .number("bler", h.bler).number("ibler", h.initialBler).number("cqi", h.cqi).number("codes", h.codes)
                    .text("mod", h.modulation).counts("mods", h.mods).int("cat", h.category)
                    .apply { if (h.qam64) put("qam64", true); if (h.dualCarrier) put("dc", true) }
                    .number("ack", h.ack).number("nack", h.nack).number("dtx", h.dtx)
                    .apply {
                        if (h.carriers.isNotEmpty()) {
                            put("cc", JSONArray().also { list ->
                                for (cc in h.carriers) {
                                    list.put(
                                        JSONObject().put("i", cc.index).put("tb", cc.transportBlocks)
                                            .number("mbps", cc.mbps).number("mbps_sched", cc.mbpsScheduled)
                                            .number("bler", cc.bler).number("cqi", cc.cqi).number("codes", cc.codes)
                                            .text("mod", cc.modulation).counts("mods", cc.mods),
                                    )
                                }
                            })
                        }
                    },
            )
        }
        w.hsupa?.let { u ->
            put(
                "hsupa",
                JSONObject().number("mbps", u.mbps).number("mbps_phy", u.mbpsPhy).int("tti", u.ttiMs)
                    .number("retx", u.retx).number("dtx", u.dtx).number("etfci", u.etfci)
                    .number("sg", u.servingGrant).number("happy", u.happy).number("dpcch", u.dpcchPower)
                    .number("ack", u.ack).number("nack", u.nack).text("sf", u.spreadingFactor).text("mod", u.modulation),
            )
        }
    }

private fun json(n: DiagNbiot, code: (Rat, Int) -> Int): JSONObject = JSONObject()
    .long("earfcn", n.earfcn).long("ul_earfcn", n.ulEarfcn).int("pci", n.pci?.let { code(Rat.LTE, it) })
    .text("op", n.operationMode).number("bw", n.bandwidthMhz).int("tx", n.txAntennas).number("scs", n.scsKhz)
    .apply { n.accessBarring?.let { put("ab", it) } }
    .int("srxlev", n.srxlev).int("rank", n.rank).int("ta", n.timingAdvance)
    .number("rsrp", n.rsrp).number("rsrq", n.rsrq).number("rssi", n.rssi).number("snr", n.snr)
    .numbers("rsrp_rx", n.rsrpRx).numbers("rsrq_rx", n.rsrqRx).numbers("rssi_rx", n.rssiRx).numbers("snr_rx", n.snrRx)
    .apply {
        if (n.cells.isNotEmpty()) {
            put("cells", JSONArray().also { list ->
                for (c in n.cells) {
                    list.put(
                        JSONArray().put(c.earfcn).put(code(Rat.LTE, c.pci))
                            .put(orNull(c.rsrp)).put(orNull(c.rsrq)).put(orNull(c.rssi)).put(c.rank ?: JSONObject.NULL),
                    )
                }
            })
        }
        n.downlink?.let { d ->
            put(
                "dl",
                JSONObject().put("tb", d.transportBlocks).number("kbps", d.kbps).number("kbps_sched", d.kbpsScheduled)
                    .number("bler", d.bler).number("ibler", d.initialBler).number("mcs", d.mcs),
            )
        }
        n.uplink?.let { u ->
            put(
                "ul",
                JSONObject().put("tb", u.transportBlocks).number("kbps", u.kbps).number("kbps_phy", u.kbpsPhy)
                    .number("bler", u.bler).number("mcs", u.mcs).number("ru", u.resourceUnits).number("rep", u.repetitions)
                    .int("tones", u.tones).number("tx", u.txPower).number("phr", u.phr).number("ack", u.ack).number("nack", u.nack),
            )
        }
        n.dci?.let { d ->
            put(
                "dci",
                JSONObject().put("n0", d.ulGrants).put("n1", d.dlGrants)
                    .number("dci_rep_n0", d.dciRepN0).number("dci_rep_n1", d.dciRepN1)
                    .number("dl_rep", d.dlRepetitions).number("ul_rep", d.ulRepetitions),
            )
        }
        n.rach?.let { r ->
            put(
                "rach",
                JSONObject().int("ecl", r.ecl).text("cp", r.cpLength).int("rep", r.repetitions).int("ra_rnti", r.raRnti)
                    .number("tx", r.txPower).number("actual_tx", r.actualTxPower)
                    .int("msg3_mcs", r.msg3Mcs).int("msg3_delay", r.msg3Delay).int("msg3_tones", r.msg3Tones)
                    .apply { r.passed?.let { put("ok", it) } },
            )
        }
    }

private fun jsonPilots(pilots: List<CdmaPilot>, rat: Rat, code: (Rat, Int) -> Int): JSONArray = JSONArray().also { list ->
    for (p in pilots) {
        list.put(
            JSONArray().put(code(rat, p.pn)).put(orNull(p.ecio)).put(p.set)
                .put(p.band ?: -1).put(p.channel ?: -1),
        )
    }
}

private fun json(c: DiagCdma, code: (Rat, Int) -> Int): JSONObject = JSONObject()
    .int("band", c.band).int("ch", c.channel).int("pn", c.pn?.let { code(Rat.CDMA, it) })
    .text("state", c.state).int("rc", c.radioConfig)
    .number("rssi", c.rssi).numbers("rssi_rx", c.rssiRx).number("ecio", c.ecio).number("tx", c.txPower).number("fer", c.fer)
    .apply { if (c.pilots.isNotEmpty()) put("pilots", jsonPilots(c.pilots, Rat.CDMA, code)) }

private fun json(e: DiagEvdo, code: (Rat, Int) -> Int): JSONObject = JSONObject()
    .int("band", e.band).int("ch", e.channel).int("pn", e.pn?.let { code(Rat.EVDO, it) })
    .text("state", e.state).text("session", e.sessionState)
    .apply { e.hybrid?.let { put("hybrid", it) } }
    .number("rssi", e.rssi).numbers("rssi_rx", e.rssiRx).number("ecio", e.ecio).number("sinr", e.sinr)
    .number("tx", e.txPower).number("tx_pilot", e.txPilotPower).number("tx_open", e.txOpenLoop).number("tx_closed", e.txClosedLoop)
    .int("drc", e.drc).number("dl_kbps", e.dlKbps).number("per", e.per)
    .apply { if (e.pilots.isNotEmpty()) put("pilots", jsonPilots(e.pilots, Rat.EVDO, code)) }

private fun round(value: Double): Any = if (value.isNaN() || value.isInfinite()) JSONObject.NULL else (value * 1000).roundToLong().let { if (it % 1000 == 0L) it / 1000 else it / 1000.0 }
private fun orNull(value: Double?): Any = value?.let(::round) ?: JSONObject.NULL
private fun numbers(values: List<Double?>): JSONArray = JSONArray().also { list -> for (value in values) list.put(orNull(value)) }

private fun JSONObject.number(key: String, value: Double?): JSONObject = apply { if (value != null && !value.isNaN() && !value.isInfinite()) put(key, round(value)) }
private fun JSONObject.int(key: String, value: Int?): JSONObject = apply { if (value != null) put(key, value) }
private fun JSONObject.long(key: String, value: Long?): JSONObject = apply { if (value != null) put(key, value) }
private fun JSONObject.text(key: String, value: String?): JSONObject = apply { if (!value.isNullOrEmpty()) put(key, value) }
private fun JSONObject.numbers(key: String, values: List<Double?>?): JSONObject = apply { if (values != null) put(key, numbers(values)) }
private fun JSONObject.counts(key: String, values: List<Long>?): JSONObject = apply { if (values != null) put(key, JSONArray().also { list -> for (value in values) list.put(value) }) }
