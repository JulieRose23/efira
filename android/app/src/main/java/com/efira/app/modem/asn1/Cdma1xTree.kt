package com.efira.app.modem.asn1

import com.efira.app.modem.qc.L3

/**
 * Bit-level decoder for CDMA2000 1xRTT layer-3 messages (3GPP2 C.S0005 / C.R1001) on F-SYNC, F-PCH, R-ACH, F-TC,
 * and R-TC. Handles an optional leading 1-byte MSG_LEN prefix and always falls back cleanly on truncated payloads.
 */
internal object Cdma1xTree {
    fun decode(pdu: ByteArray, channel: String?, uplink: Boolean?): AsnNode? {
        if (pdu.isEmpty()) return null
        val startOffset = messageStartOffset(pdu, channel)
        val body = if (startOffset > 0) pdu.copyOfRange(startOffset, pdu.size) else pdu
        val msgType = body[0].toInt() and 0xFF
        val name = messageName(channel, msgType)
        val r = Bits(body, 8)
        val out = ArrayList<AsnNode>()
        channel?.let { out += leaf("channel", it) }
        uplink?.let { out += leaf("direction", if (it) "Uplink" else "Downlink") }
        if (startOffset > 0) out += leaf("msgLen", (pdu[0].toInt() and 0xFF).toString())
        out += leaf("messageType", "0x%02X ($name)".format(msgType))

        when (channel) {
            "F-SYNC" -> if (msgType == 0x01) syncChannel(r, out)
            "F-PCH" -> pagingChannel(msgType, r, out)
            "R-ACH" -> accessChannel(msgType, r, out)
            "F-TC" -> fwdTrafficChannel(msgType, r, out)
            "R-TC" -> revTrafficChannel(msgType, r, out)
        }

        if (r.remaining > 0) {
            out += leaf("remainingBits", "${r.remaining}")
            val remBytes = r.remainingBytes()
            if (remBytes.isNotEmpty()) out += leaf("remainingData", AsnSchema.hex(remBytes))
        }
        return AsnNode(name, null, out)
    }

    /** Returns 1 if [pdu] begins with a 1-byte MSG_LEN prefix, else 0. */
    fun messageStartOffset(pdu: ByteArray, channel: String?): Int {
        if (pdu.size < 2) return 0
        val len = pdu[0].toInt() and 0xFF
        if (len != pdu.size && len != pdu.size - 1 && len != pdu.size + 1) return 0
        val map = when (channel) {
            "R-ACH" -> L3.CDMA_ACCESS_TYPES
            "R-TC" -> L3.CDMA_REV_TC_TYPES
            "F-PCH" -> L3.CDMA_PAGING_TYPES
            "F-TC" -> L3.CDMA_FWD_TC_TYPES
            "F-SYNC" -> return if (pdu[0].toInt() and 0xFF != 0x01 && pdu[1].toInt() and 0xFF == 0x01) 1 else 0
            else -> return 0
        }
        val b0 = pdu[0].toInt() and 0xFF
        val b1 = pdu[1].toInt() and 0xFF
        return if (b0 !in map && b1 in map) 1 else 0
    }

    fun messageName(channel: String?, msgType: Int): String = when (channel) {
        "R-ACH" -> L3.CDMA_ACCESS_TYPES[msgType] ?: "Access Message 0x%02X".format(msgType)
        "R-TC" -> L3.CDMA_REV_TC_TYPES[msgType] ?: "Rev Traffic Message 0x%02X".format(msgType)
        "F-SYNC" -> if (msgType == 0x01) "Sync Channel Message" else "Sync Message 0x%02X".format(msgType)
        "F-PCH" -> L3.CDMA_PAGING_TYPES[msgType] ?: "Paging Message 0x%02X".format(msgType)
        "F-TC" -> L3.CDMA_FWD_TC_TYPES[msgType] ?: "Fwd Traffic Message 0x%02X".format(msgType)
        else -> "CDMA Message 0x%02X".format(msgType)
    }

    // ── F-SYNC ───────────────────────────────────────────────────────────────

    private fun syncChannel(r: Bits, out: MutableList<AsnNode>) {
        val pRev = r.read(8) ?: return
        val minPRev = r.read(8) ?: return
        val sid = r.read(15) ?: return
        val nid = r.read(16) ?: return
        val pilotPn = r.read(9) ?: return
        val lcState = r.readLong(42) ?: return
        val sysTime = r.readLong(36) ?: return
        val lpSec = r.read(8) ?: return
        val ltmOff = r.readSigned(6) ?: return
        val daylt = r.read(1) ?: return
        val prat = r.read(2) ?: return
        out += leaf("pRev", pRev.toString())
        out += leaf("minPRev", minPRev.toString())
        out += leaf("sid", sid.toString())
        out += leaf("nid", nid.toString())
        out += leaf("pilotPn", "$pilotPn (${pilotPn * 64} chips)")
        out += leaf("lcState", "0x%011X".format(lcState))
        out += leaf("sysTime", sysTime.toString())
        out += leaf("lpSec", "$lpSec s")
        out += leaf("ltmOff", formatLtmOff(ltmOff))
        out += leaf("daylt", if (daylt == 1) "DST" else "standard")
        out += leaf("prat", when (prat) { 0 -> "0 (4800 bps)"; 1 -> "1 (9600 bps)"; else -> prat.toString() })
        r.read(11)?.let { out += leaf("cdmaFreq", it.toString()) }
    }

    // ── F-PCH ────────────────────────────────────────────────────────────────

    private fun pagingChannel(msgType: Int, r: Bits, out: MutableList<AsnNode>) {
        when (msgType) {
            0x01 -> systemParameters(r, out)
            0x02 -> accessParameters(r, out)
            0x03 -> neighborList(r, out, extended = false)
            0x0E, 0x16 -> neighborList(r, out, extended = true)
            0x04 -> cdmaChannelList(r, out)
            0x05, 0x06, 0x11, 0x17 -> pageMessage(msgType, r, out)
            0x07 -> {
                if (pagingAddressHeader(r, out) == null) return
                orderFields(r, out)
            }
            0x08 -> channelAssignment(r, out, extended = false)
            0x15 -> channelAssignment(r, out, extended = true)
            0x09 -> dataBurst(r, out)
            0x0A -> {
                if (pagingAddressHeader(r, out) == null) return
                r.read(24)?.let { out += leaf("randu", "0x%06X".format(it)) }
            }
            0x0B -> {
                if (pagingAddressHeader(r, out) == null) return
                r.readLong(56)?.let { out += leaf("randssd", "0x%014X".format(it)) }
            }
            0x0C -> {
                if (pagingAddressHeader(r, out) == null) return
                infoRecords(r, out)
            }
            0x0D -> extendedSystemParameters(r, out)
            0x0F -> {
                if (pagingAddressHeader(r, out) == null) return
                r.read(8)?.let { out += leaf("recordType", it.toString()) }
            }
            0x10, 0x12 -> serviceRedirection(r, out)
            0x13 -> tmsiAssignment(r, out)
        }
    }

    private fun systemParameters(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("pilotPn", (r.read(9) ?: return).toString())
        out += leaf("configMsgSeq", (r.read(6) ?: return).toString())
        out += leaf("sid", (r.read(15) ?: return).toString())
        out += leaf("nid", (r.read(16) ?: return).toString())
        out += leaf("regZone", (r.read(12) ?: return).toString())
        out += leaf("totalZones", (r.read(3) ?: return).toString())
        out += leaf("zoneTimer", (r.read(3) ?: return).toString())
        out += leaf("multSids", bool(r.read(1) ?: return))
        out += leaf("multNids", bool(r.read(1) ?: return))
        out += leaf("baseId", (r.read(16) ?: return).toString())
        out += leaf("baseClass", (r.read(4) ?: return).toString())
        out += leaf("pageChan", (r.read(3) ?: return).toString())
        out += leaf("maxSlotCycleIndex", (r.read(3) ?: return).toString())
        out += leaf("homeReg", bool(r.read(1) ?: return))
        out += leaf("forSidReg", bool(r.read(1) ?: return))
        out += leaf("forNidReg", bool(r.read(1) ?: return))
        out += leaf("powerUpReg", bool(r.read(1) ?: return))
        out += leaf("powerDownReg", bool(r.read(1) ?: return))
        out += leaf("parameterReg", bool(r.read(1) ?: return))
        out += leaf("regPrd", (r.read(7) ?: return).toString())
        val lat = r.readSigned(22) ?: return
        val lon = r.readSigned(23) ?: return
        out += leaf("baseLat", "%.5f deg".format(lat * 0.25 / 3600.0))
        out += leaf("baseLong", "%.5f deg".format(lon * 0.25 / 3600.0))
        out += leaf("regDist", (r.read(11) ?: return).toString())
        out += leaf("srchWinA", (r.read(4) ?: return).toString())
        out += leaf("srchWinN", (r.read(4) ?: return).toString())
        out += leaf("srchWinR", (r.read(4) ?: return).toString())
        out += leaf("nghbMaxAge", (r.read(4) ?: return).toString())
        out += leaf("pwrRepThresh", (r.read(5) ?: return).toString())
        out += leaf("pwrRepFrames", (r.read(4) ?: return).toString())
        out += leaf("pwrThreshEnable", bool(r.read(1) ?: return))
        out += leaf("pwrPeriodEnable", bool(r.read(1) ?: return))
        out += leaf("pwrRepDelay", (r.read(5) ?: return).toString())
        out += leaf("rescan", bool(r.read(1) ?: return))
        out += leaf("tAdd", "-${(r.read(6) ?: return) * 0.5} dB")
        out += leaf("tDrop", "-${(r.read(6) ?: return) * 0.5} dB")
        out += leaf("tComp", "${(r.read(4) ?: return) * 0.5} dB")
        out += leaf("tTdrop", (r.read(4) ?: return).toString())
        val extSys = r.read(1) ?: return
        out += leaf("extSysParameter", bool(extSys))
        r.read(1)?.let { out += leaf("extGlobalRedirect", bool(it)) }
        r.read(1)?.let { out += leaf("extDisplay", bool(it)) }
        r.read(8)?.let { out += leaf("lpSec", "$it s") }
        r.readSigned(6)?.let { out += leaf("ltmOff", formatLtmOff(it)) }
        r.read(1)?.let { out += leaf("daylt", if (it == 1) "DST" else "standard") }
        r.read(6)?.let { out += leaf("softSlope", it.toString()) }
        r.readSigned(6)?.let { out += leaf("addIntercept", it.toString()) }
        r.readSigned(6)?.let { out += leaf("dropIntercept", it.toString()) }
        r.read(8)?.let { out += leaf("packetZoneId", it.toString()) }
        r.read(3)?.let { out += leaf("maxNumAltSo", it.toString()) }
        val reselect = r.read(1) ?: return
        out += leaf("reselectIncluded", bool(reselect))
        if (reselect == 1) {
            r.read(5)?.let { out += leaf("ecThresh", "-$it dB") }
            r.read(5)?.let { out += leaf("ecIoThresh", "-${it * 0.5} dB") }
        }
    }

    private fun extendedSystemParameters(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("pilotPn", (r.read(9) ?: return).toString())
        out += leaf("configMsgSeq", (r.read(6) ?: return).toString())
        out += leaf("deleteForTmsi", bool(r.read(1) ?: return))
        out += leaf("useTmsi", bool(r.read(1) ?: return))
        out += leaf("prefMsIdType", (r.read(2) ?: return).toString())
        val mccRaw = r.read(10) ?: return
        val mncRaw = r.read(7) ?: return
        out += leaf("mcc", decodeMcc(mccRaw))
        out += leaf("imsi11_12", decodeMnc(mncRaw))
        val tmsiZoneLen = r.read(4) ?: return
        out += leaf("tmsiZoneLen", tmsiZoneLen.toString())
        if (tmsiZoneLen in 1..8) {
            r.readBytes(tmsiZoneLen)?.let { out += leaf("tmsiZone", AsnSchema.hex(it)) }
        }
        r.read(5)?.let { out += leaf("bcastIndex", it.toString()) }
        r.read(1)?.let { out += leaf("imsiT_Supported", bool(it)) }
        r.read(8)?.let { out += leaf("pRev", it.toString()) }
        r.read(8)?.let { out += leaf("minPRev", it.toString()) }
        r.read(1)?.let { out += leaf("softHandoff", bool(it)) }
        r.read(6)?.let { out += leaf("softSlope", it.toString()) }
        r.readSigned(6)?.let { out += leaf("addIntercept", it.toString()) }
        r.readSigned(6)?.let { out += leaf("dropIntercept", it.toString()) }
        r.read(8)?.let { out += leaf("packetZoneId", it.toString()) }
        r.read(3)?.let { out += leaf("maxNumAltSo", it.toString()) }
        val reselect = r.read(1) ?: return
        out += leaf("reselectIncluded", bool(reselect))
        if (reselect == 1) {
            r.read(5)?.let { out += leaf("ecThresh", "-$it dB") }
            r.read(5)?.let { out += leaf("ecIoThresh", "-${it * 0.5} dB") }
        }
        val qpch = r.read(1) ?: return
        out += leaf("qpchSupported", bool(qpch))
        if (qpch == 1) {
            r.read(2)?.let { out += leaf("numQpch", (it + 1).toString()) }
            r.read(1)?.let { out += leaf("qpchRate", if (it == 0) "4800 bps" else "9600 bps") }
            r.readSigned(3)?.let { out += leaf("qpchPowerLevelPage", "$it dB") }
            val cci = r.read(1) ?: return
            out += leaf("cciSupported", bool(cci))
            if (cci == 1) r.readSigned(3)?.let { out += leaf("qpchPowerLevelConfig", "$it dB") }
        }
        r.read(1)?.let { out += leaf("sridSupported", bool(it)) }
        r.read(1)?.let { out += leaf("bcchSupported", bool(it)) }
        r.read(1)?.let { out += leaf("fccchSupported", bool(it)) }
    }

    private fun accessParameters(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("pilotPn", (r.read(9) ?: return).toString())
        out += leaf("accMsgSeq", (r.read(6) ?: return).toString())
        out += leaf("accChan", (r.read(5) ?: return).toString())
        out += leaf("nomPwr", "${r.readSigned(4) ?: return} dB")
        out += leaf("initPwr", "${r.readSigned(5) ?: return} dB")
        out += leaf("pwrStep", "${r.read(3) ?: return} dB")
        out += leaf("numStep", (r.read(4) ?: return).toString())
        out += leaf("maxCapSz", (r.read(3) ?: return).toString())
        out += leaf("pamSz", (r.read(4) ?: return).toString())
        out += leaf("psist0_9", (r.read(6) ?: return).toString())
        out += leaf("psist10", (r.read(3) ?: return).toString())
        out += leaf("psist11", (r.read(3) ?: return).toString())
        out += leaf("psist12", (r.read(3) ?: return).toString())
        out += leaf("psist13", (r.read(3) ?: return).toString())
        out += leaf("psist14", (r.read(3) ?: return).toString())
        out += leaf("psist15", (r.read(3) ?: return).toString())
        out += leaf("msgPsist", (r.read(3) ?: return).toString())
        out += leaf("regPsist", (r.read(3) ?: return).toString())
        out += leaf("probePnRan", (r.read(4) ?: return).toString())
        out += leaf("accTmo", (r.read(4) ?: return).toString())
        out += leaf("probeBkoff", (r.read(4) ?: return).toString())
        out += leaf("bkoff", (r.read(4) ?: return).toString())
        out += leaf("maxReqSeq", (r.read(4) ?: return).toString())
        out += leaf("maxRspSeq", (r.read(4) ?: return).toString())
        val auth = r.read(2) ?: return
        out += leaf("auth", auth.toString())
        if (auth == 1) r.readLong(32)?.let { out += leaf("rand", "0x%08X".format(it)) }
        r.read(1)?.let { out += leaf("nomPwrExt", bool(it)) }
    }

    private fun neighborList(r: Bits, out: MutableList<AsnNode>, extended: Boolean) {
        out += leaf("pilotPn", (r.read(9) ?: return).toString())
        out += leaf("configMsgSeq", (r.read(6) ?: return).toString())
        val pilotInc = r.read(4) ?: return
        out += leaf("pilotInc", pilotInc.toString())
        val list = ArrayList<AsnNode>()
        var idx = 0
        while (idx < 40 && r.remaining >= 12) {
            val ng = ArrayList<AsnNode>()
            val cfg = r.read(3) ?: break
            val pn = r.read(9) ?: break
            ng += leaf("nghbConfig", cfg.toString())
            ng += leaf("nghbPn", pn.toString())
            if (extended) {
                r.read(4)?.let { ng += leaf("srchWinN", it.toString()) }
                val band = r.read(1) ?: break
                if (band == 1) {
                    r.read(5)?.let { ng += leaf("nghbBand", it.toString()) }
                    r.read(11)?.let { ng += leaf("nghbFreq", it.toString()) }
                }
                val timing = r.read(1) ?: break
                if (timing == 1) {
                    r.read(6)?.let { ng += leaf("nghbTxOffset", it.toString()) }
                    r.read(4)?.let { ng += leaf("nghbTxDuration", it.toString()) }
                    r.read(7)?.let { ng += leaf("nghbTxPeriod", it.toString()) }
                }
            }
            list += AsnNode("[${idx++}]", null, ng)
        }
        if (list.isNotEmpty()) out += AsnNode("neighbors", null, list)
    }

    private fun cdmaChannelList(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("pilotPn", (r.read(9) ?: return).toString())
        out += leaf("configMsgSeq", (r.read(6) ?: return).toString())
        val freqs = ArrayList<AsnNode>()
        var idx = 0
        while (idx < 16 && r.remaining >= 11) {
            val freq = r.read(11) ?: break
            freqs += leaf("[${idx++}]", freq.toString())
        }
        if (freqs.isNotEmpty()) out += AsnNode("cdmaFreqs", null, freqs)
    }

    private fun pageMessage(msgType: Int, r: Bits, out: MutableList<AsnNode>) {
        out += leaf("configMsgSeq", (r.read(6) ?: return).toString())
        out += leaf("accMsgSeq", (r.read(6) ?: return).toString())
        out += leaf("class0Done", bool(r.read(1) ?: return))
        out += leaf("class1Done", bool(r.read(1) ?: return))
        if (msgType == 0x11 || msgType == 0x17) {
            out += leaf("tmsiDone", bool(r.read(1) ?: return))
            out += leaf("orderedTmsis", bool(r.read(1) ?: return))
            out += leaf("broadcastDone", bool(r.read(1) ?: return))
            if (msgType == 0x17) r.read(1)?.let { out += leaf("slottedClass0Done", bool(it)) }
            r.read(3)?.let { out += leaf("addLength", it.toString()) }
        }
        val records = ArrayList<AsnNode>()
        var idx = 0
        while (idx < 16 && r.remaining >= 8) {
            val rec = ArrayList<AsnNode>()
            val pageClass = r.read(2) ?: break
            val pageSubclass = r.read(2) ?: break
            val msgSeq = r.read(2) ?: break
            val special = r.read(1) ?: break
            rec += leaf("pageClass", pageClass.toString())
            rec += leaf("pageSubclass", pageSubclass.toString())
            rec += leaf("msgSeq", msgSeq.toString())
            rec += leaf("specialService", bool(special))
            if (special == 1) r.read(16)?.let { rec += leaf("serviceOption", formatServiceOption(it)) }
            when (pageClass) {
                0 -> r.readLong(34)?.let { rec += leaf("imsi", it.toString()) }
                1 -> r.readLong(32)?.let { rec += leaf("esn", "0x%08X".format(it)) }
                2 -> r.readLong(32)?.let { rec += leaf("tmsi", "0x%08X".format(it)) }
            }
            records += AsnNode("[${idx++}]", null, rec)
        }
        if (records.isNotEmpty()) out += AsnNode("pageRecords", null, records)
    }

    private fun channelAssignment(r: Bits, out: MutableList<AsnNode>, extended: Boolean) {
        if (pagingAddressHeader(r, out) == null) return
        val assignMode = r.read(3) ?: return
        out += leaf("assignMode", assignMode.toString())
        val freqIncl = r.read(1) ?: return
        out += leaf("freqIncl", bool(freqIncl))
        if (freqIncl == 1) {
            r.read(5)?.let { out += leaf("bandClass", it.toString()) }
            r.read(11)?.let { out += leaf("cdmaFreq", it.toString()) }
        }
        r.read(4)?.let { out += leaf("frameOffset", it.toString()) }
        r.read(8)?.let { out += leaf("codeChan", it.toString()) }
        r.read(2)?.let { out += leaf("encryptMode", it.toString()) }
        if (extended) {
            r.read(3)?.let { out += leaf("forRc", "RC${it + 1}") }
            r.read(3)?.let { out += leaf("revRc", "RC${it + 1}") }
            r.read(9)?.let { out += leaf("pilotPn", it.toString()) }
            r.read(1)?.let { out += leaf("pwrCombInd", bool(it)) }
            r.read(2)?.let { out += leaf("grantedMode", it.toString()) }
            r.read(1)?.let { out += leaf("bypassAlertAnswer", bool(it)) }
        } else {
            r.read(2)?.let { out += leaf("rc", it.toString()) }
        }
    }

    private fun serviceRedirection(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("returnIfFail", bool(r.read(1) ?: return))
        out += leaf("deleteTmsi", bool(r.read(1) ?: return))
        val recType = r.read(4) ?: return
        out += leaf("recordType", recType.toString())
        val recLen = r.read(8) ?: return
        out += leaf("recordLen", "$recLen bytes")
        if (recLen >= 1 && r.remaining >= 5) {
            r.read(5)?.let { out += leaf("bandClass", it.toString()) }
            val freqs = ArrayList<AsnNode>()
            var idx = 0
            while (idx < 16 && r.remaining >= 11) {
                freqs += leaf("[${idx++}]", (r.read(11) ?: break).toString())
            }
            if (freqs.isNotEmpty()) out += AsnNode("cdmaFreqs", null, freqs)
        }
    }

    private fun tmsiAssignment(r: Bits, out: MutableList<AsnNode>) {
        if (pagingAddressHeader(r, out) == null) return
        val zoneLen = r.read(4) ?: return
        out += leaf("tmsiZoneLen", zoneLen.toString())
        if (zoneLen in 1..8) r.readBytes(zoneLen)?.let { out += leaf("tmsiZone", AsnSchema.hex(it)) }
        r.readLong(32)?.let { out += leaf("tmsiCode", "0x%08X".format(it)) }
        r.read(16)?.let { out += leaf("tmsiExpTime", it.toString()) }
    }

    // ── R-ACH ────────────────────────────────────────────────────────────────

    private fun accessChannel(msgType: Int, r: Bits, out: MutableList<AsnNode>) {
        if (accessAddressHeader(r, out) == null) return
        when (msgType) {
            0x01 -> {
                val regType = r.read(4) ?: return
                out += leaf("regType", "$regType (${REG_TYPES[regType] ?: "unknown"})")
                r.read(3)?.let { out += leaf("slotCycleIndex", it.toString()) }
                r.read(8)?.let { out += leaf("mobPRev", it.toString()) }
                r.read(8)?.let { out += leaf("scm", "0x%02X".format(it)) }
                r.read(1)?.let { out += leaf("mobTerm", bool(it)) }
                r.read(3)?.let { out += leaf("returnCause", it.toString()) }
            }
            0x02 -> orderFields(r, out)
            0x03 -> dataBurst(r, out)
            0x04 -> origination(r, out)
            0x05 -> pageResponse(r, out)
            0x06 -> r.read(18)?.let { out += leaf("authu", "0x%05X".format(it)) }
            0x07 -> infoRecords(r, out)
            0x09 -> r.read(1)?.let { out += leaf("ssdUpdateStatus", if (it == 1) "success" else "failure") }
            0x0A -> {
                r.read(3)?.let { out += leaf("slotCycleIndex", it.toString()) }
                r.read(8)?.let { out += leaf("mobPRev", it.toString()) }
            }
            0x0C -> infoRecords(r, out)
        }
    }

    private fun origination(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("mobTerm", bool(r.read(1) ?: return))
        out += leaf("slotCycleIndex", (r.read(3) ?: return).toString())
        out += leaf("mobPRev", (r.read(8) ?: return).toString())
        out += leaf("scm", "0x%02X".format(r.read(8) ?: return))
        out += leaf("requestMode", (r.read(3) ?: return).toString())
        val special = r.read(1) ?: return
        out += leaf("specialService", bool(special))
        if (special == 1) r.read(16)?.let { out += leaf("serviceOption", formatServiceOption(it)) }
        out += leaf("pm", bool(r.read(1) ?: return))
        val digitMode = r.read(1) ?: return
        out += leaf("digitMode", if (digitMode == 0) "DTMF (4-bit)" else "ASCII (8-bit)")
        val moreFields = r.read(1) ?: return
        out += leaf("moreFields", bool(moreFields))
        val numFields = r.read(8) ?: return
        out += leaf("numFields", numFields.toString())
        if (numFields in 1..64) {
            decodeDigits(r, numFields, digitMode)?.let { out += leaf("calledPartyNumber", it) }
        }
        r.read(1)?.let { out += leaf("drs", bool(it)) }
        r.read(2)?.let { out += leaf("chInd", it.toString()) }
        r.read(8)?.let { out += leaf("prev", it.toString()) }
        r.read(3)?.let { out += leaf("srid", it.toString()) }
    }

    private fun pageResponse(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("mobTerm", bool(r.read(1) ?: return))
        out += leaf("slotCycleIndex", (r.read(3) ?: return).toString())
        out += leaf("mobPRev", (r.read(8) ?: return).toString())
        out += leaf("scm", "0x%02X".format(r.read(8) ?: return))
        out += leaf("requestMode", (r.read(3) ?: return).toString())
        val special = r.read(1) ?: return
        out += leaf("specialService", bool(special))
        if (special == 1) r.read(16)?.let { out += leaf("serviceOption", formatServiceOption(it)) }
        r.read(1)?.let { out += leaf("pm", bool(it)) }
        r.read(2)?.let { out += leaf("chInd", it.toString()) }
        r.read(3)?.let { out += leaf("srid", it.toString()) }
    }

    // ── F-TC ─────────────────────────────────────────────────────────────────

    private fun fwdTrafficChannel(msgType: Int, r: Bits, out: MutableList<AsnNode>) {
        if (trafficHeader(r, out) == null) return
        when (msgType) {
            0x01 -> orderFields(r, out)
            0x02 -> r.read(24)?.let { out += leaf("authu", "0x%06X".format(it)) }
            0x03, 0x0E -> infoRecords(r, out)
            0x04 -> dataBurst(r, out)
            0x05, 0x11, 0x17, 0x1B -> handoffDirection(msgType, r, out)
            0x07 -> inTrafficSystemParameters(r, out)
            0x08 -> neighborList(r, out, extended = false)
            0x09 -> dtmfBurst(r, out)
            0x0A -> powerControlParameters(r, out)
            0x0D -> r.readLong(56)?.let { out += leaf("randssd", "0x%014X".format(it)) }
            0x10 -> r.read(8)?.let { out += leaf("recordType", it.toString()) }
            0x12, 0x13, 0x14 -> serviceNegotiation(msgType, r, out)
            0x15 -> serviceOptionControl(r, out)
            0x22 -> extendedRelease(r, out)
        }
    }

    private fun handoffDirection(msgType: Int, r: Bits, out: MutableList<AsnNode>) {
        val useTime = r.read(1) ?: return
        out += leaf("useTime", bool(useTime))
        if (useTime == 1) r.read(6)?.let { out += leaf("actionTime", it.toString()) }
        r.read(2)?.let { out += leaf("hdSeq", it.toString()) }
        r.read(4)?.let { out += leaf("srchWinA", it.toString()) }
        if (msgType == 0x11 || msgType == 0x17 || msgType == 0x1B) {
            r.read(6)?.let { out += leaf("tAdd", "-${it * 0.5} dB") }
            r.read(6)?.let { out += leaf("tDrop", "-${it * 0.5} dB") }
            r.read(4)?.let { out += leaf("tComp", "${it * 0.5} dB") }
            r.read(4)?.let { out += leaf("tTdrop", it.toString()) }
            val bandIncl = r.read(1) ?: return
            if (bandIncl == 1) {
                r.read(5)?.let { out += leaf("bandClass", it.toString()) }
                r.read(11)?.let { out += leaf("cdmaFreq", it.toString()) }
            }
            r.read(4)?.let { out += leaf("frameOffset", it.toString()) }
        }
        val active = ArrayList<AsnNode>()
        var idx = 0
        while (idx < 6 && r.remaining >= 18) {
            val pn = r.read(9) ?: break
            val pwrComb = r.read(1) ?: break
            val codeChan = r.read(8) ?: break
            val fields = arrayListOf(
                leaf("pilotPn", pn.toString()),
                leaf("pwrCombInd", bool(pwrComb)),
                leaf("codeChan", codeChan.toString()),
            )
            if (msgType == 0x17 || msgType == 0x1B) r.read(2)?.let { fields += leaf("qofMaskId", it.toString()) }
            active += AsnNode("[${idx++}]", null, fields)
        }
        if (active.isNotEmpty()) out += AsnNode("activeSet", null, active)
    }

    private fun inTrafficSystemParameters(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("sid", (r.read(15) ?: return).toString())
        out += leaf("nid", (r.read(16) ?: return).toString())
        out += leaf("srchWinA", (r.read(4) ?: return).toString())
        out += leaf("srchWinN", (r.read(4) ?: return).toString())
        out += leaf("srchWinR", (r.read(4) ?: return).toString())
        out += leaf("nghbMaxAge", (r.read(4) ?: return).toString())
        out += leaf("tAdd", "-${(r.read(6) ?: return) * 0.5} dB")
        out += leaf("tDrop", "-${(r.read(6) ?: return) * 0.5} dB")
        out += leaf("tComp", "${(r.read(4) ?: return) * 0.5} dB")
        out += leaf("tTdrop", (r.read(4) ?: return).toString())
    }

    private fun powerControlParameters(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("pwrRepThresh", (r.read(5) ?: return).toString())
        out += leaf("pwrRepFrames", (r.read(4) ?: return).toString())
        out += leaf("pwrThreshEnable", bool(r.read(1) ?: return))
        out += leaf("pwrPeriodEnable", bool(r.read(1) ?: return))
        out += leaf("pwrRepDelay", (r.read(5) ?: return).toString())
    }

    private fun serviceNegotiation(msgType: Int, r: Bits, out: MutableList<AsnNode>) {
        out += leaf(if (msgType == 0x14) "servConSeq" else "reqSeq", (r.read(3) ?: return).toString())
        if (msgType == 0x14) {
            val useTime = r.read(1) ?: return
            out += leaf("useTime", bool(useTime))
            if (useTime == 1) r.read(6)?.let { out += leaf("actionTime", it.toString()) }
        }
        r.read(16)?.let { out += leaf("forMuxOpt", "0x%04X".format(it)) }
        r.read(16)?.let { out += leaf("revMuxOpt", "0x%04X".format(it)) }
        r.read(8)?.let { out += leaf("forRates", "0x%02X".format(it)) }
        r.read(8)?.let { out += leaf("revRates", "0x%02X".format(it)) }
        val numCon = r.read(3) ?: return
        out += leaf("numCon", numCon.toString())
        val cons = ArrayList<AsnNode>()
        for (i in 0 until numCon) {
            val conRef = r.read(3) ?: break
            val so = r.read(16) ?: break
            val forTraffic = r.read(4) ?: break
            val revTraffic = r.read(4) ?: break
            cons += AsnNode("[$i]", null, listOf(
                leaf("conRef", conRef.toString()),
                leaf("serviceOption", formatServiceOption(so)),
                leaf("forTraffic", forTraffic.toString()),
                leaf("revTraffic", revTraffic.toString()),
            ))
        }
        if (cons.isNotEmpty()) out += AsnNode("connections", null, cons)
    }

    private fun serviceOptionControl(r: Bits, out: MutableList<AsnNode>) {
        r.read(3)?.let { out += leaf("conRef", it.toString()) }
        r.read(8)?.let { out += leaf("ctlRecType", it.toString()) }
    }

    // ── R-TC ─────────────────────────────────────────────────────────────────

    private fun revTrafficChannel(msgType: Int, r: Bits, out: MutableList<AsnNode>) {
        if (trafficHeader(r, out) == null) return
        when (msgType) {
            0x01 -> orderFields(r, out)
            0x02 -> r.read(18)?.let { out += leaf("authu", "0x%05X".format(it)) }
            0x03, 0x08 -> infoRecords(r, out)
            0x04 -> dataBurst(r, out)
            0x05, 0x19 -> psmm(r, out)
            0x06 -> powerMeasurementReport(r, out)
            0x07 -> dtmfBurst(r, out)
            0x0A, 0x10 -> r.read(2)?.let { out += leaf("lastHdmSeq", it.toString()) }
            0x14 -> r.read(1)?.let { out += leaf("pwrCtlStatus", it.toString()) }
            0x1C -> extendedRelease(r, out)
        }
    }

    private fun psmm(r: Bits, out: MutableList<AsnNode>) {
        val refPn = r.read(9) ?: return
        val refStr = r.read(6) ?: return
        val refKeep = r.read(1) ?: return
        out += leaf("refPn", refPn.toString())
        out += leaf("pilotStrength", "-${refStr * 0.5} dB")
        out += leaf("keep", bool(refKeep))
        val pilots = ArrayList<AsnNode>()
        var idx = 0
        while (idx < 16 && r.remaining >= 16) {
            val phase = r.read(9) ?: break
            val strength = r.read(6) ?: break
            val keep = r.read(1) ?: break
            pilots += AsnNode("[${idx++}]", null, listOf(
                leaf("pilotPnPhase", phase.toString()),
                leaf("pilotStrength", "-${strength * 0.5} dB"),
                leaf("keep", bool(keep)),
            ))
        }
        if (pilots.isNotEmpty()) out += AsnNode("pilots", null, pilots)
    }

    private fun powerMeasurementReport(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("errorsDetected", (r.read(5) ?: return).toString())
        out += leaf("pwrMeasFrames", (r.read(10) ?: return).toString())
        out += leaf("lastHdmSeq", (r.read(2) ?: return).toString())
        r.read(4)?.let { out += leaf("numPilots", it.toString()) }
    }

    // ── Shared headers & helpers ─────────────────────────────────────────────

    private fun pagingAddressHeader(r: Bits, out: MutableList<AsnNode>): Unit? {
        val msIdType = r.read(3) ?: return null
        out += leaf("msIdType", msIdType.toString())
        when (msIdType) {
            0 -> out += leaf("imsi", (r.readLong(34) ?: return null).toString())
            1 -> out += leaf("esn", "0x%08X".format(r.readLong(32) ?: return null))
            2 -> out += leaf("tmsi", "0x%08X".format(r.readLong(32) ?: return null))
        }
        return Unit
    }

    private fun accessAddressHeader(r: Bits, out: MutableList<AsnNode>): Unit? {
        val msIdType = r.read(3) ?: return null
        out += leaf("msIdType", msIdType.toString())
        when (msIdType) {
            0 -> out += leaf("imsi", (r.readLong(34) ?: return null).toString())
            1 -> out += leaf("esn", "0x%08X".format(r.readLong(32) ?: return null))
            2 -> out += leaf("tmsi", "0x%08X".format(r.readLong(32) ?: return null))
        }
        val authMode = r.read(2) ?: return null
        out += leaf("authMode", authMode.toString())
        if (authMode == 1) {
            r.read(18)?.let { out += leaf("authr", "0x%05X".format(it)) }
            r.read(8)?.let { out += leaf("randc", "0x%02X".format(it)) }
            r.read(6)?.let { out += leaf("count", it.toString()) }
        }
        return Unit
    }

    private fun trafficHeader(r: Bits, out: MutableList<AsnNode>): Unit? {
        out += leaf("ackSeq", (r.read(3) ?: return null).toString())
        out += leaf("msgSeq", (r.read(3) ?: return null).toString())
        out += leaf("ackReq", bool(r.read(1) ?: return null))
        out += leaf("encryption", (r.read(2) ?: return null).toString())
        return Unit
    }

    private fun orderFields(r: Bits, out: MutableList<AsnNode>) {
        val order = r.read(6) ?: return
        out += leaf("order", "$order (${ORDERS[order] ?: "unknown"})")
        val addLen = r.read(3) ?: return
        out += leaf("addRecordLen", addLen.toString())
        if (addLen > 0) r.read(8)?.let { out += leaf("ordq", "0x%02X".format(it)) }
    }

    private fun dataBurst(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("msgNumber", (r.read(8) ?: return).toString())
        out += leaf("burstType", (r.read(6) ?: return).toString())
        out += leaf("numMsgs", (r.read(8) ?: return).toString())
        val numFields = r.read(8) ?: return
        out += leaf("numFields", numFields.toString())
        if (numFields > 0) r.readBytes(numFields)?.let { out += leaf("charData", AsnSchema.hex(it)) }
    }

    private fun dtmfBurst(r: Bits, out: MutableList<AsnNode>) {
        val numDigits = r.read(8) ?: return
        out += leaf("numDigits", numDigits.toString())
        r.read(3)?.let { out += leaf("dtmfOnLength", it.toString()) }
        r.read(3)?.let { out += leaf("dtmfOffLength", it.toString()) }
        if (numDigits in 1..64) decodeDigits(r, numDigits, digitMode = 0)?.let { out += leaf("digits", it) }
    }

    private fun extendedRelease(r: Bits, out: MutableList<AsnNode>) {
        r.read(8)?.let { out += leaf("releaseReason", it.toString()) }
        val useTime = r.read(1) ?: return
        out += leaf("useTime", bool(useTime))
        if (useTime == 1) r.read(6)?.let { out += leaf("actionTime", it.toString()) }
    }

    private fun infoRecords(r: Bits, out: MutableList<AsnNode>) {
        val records = ArrayList<AsnNode>()
        var idx = 0
        while (idx < 16 && r.remaining >= 16) {
            val recType = r.read(8) ?: break
            val recLen = r.read(8) ?: break
            val data = r.readBytes(recLen) ?: break
            val label = INFO_RECORD_TYPES[recType] ?: "Type $recType"
            val value = when (recType) {
                0x00, 0x0E -> String(data, Charsets.US_ASCII)
                else -> AsnSchema.hex(data)
            }
            records += AsnNode("[${idx++}]", null, listOf(leaf("recordType", "$recType ($label)"), leaf("value", value)))
        }
        if (records.isNotEmpty()) out += AsnNode("infoRecords", null, records)
    }

    private fun decodeDigits(r: Bits, count: Int, digitMode: Int): String? {
        val sb = StringBuilder(count)
        repeat(count) {
            if (digitMode == 0) {
                val d = r.read(4) ?: return sb.toString().ifEmpty { null }
                sb.append(DTMF_CHARS.getOrElse(d) { '?' })
            } else {
                val c = r.read(8) ?: return sb.toString().ifEmpty { null }
                sb.append(if (c in 0x20..0x7E) c.toChar() else '.')
            }
        }
        return sb.toString()
    }

    /** C.S0005 §2.3.1.1 10-bit MCC decoding (each digit offset by +1 mod 10). */
    private fun decodeMcc(raw: Int): String {
        val v = raw + 111
        val d1 = (v / 100) % 10
        val d2 = (v / 10) % 10
        val d3 = v % 10
        return "$d1$d2$d3"
    }

    /** C.S0005 §2.3.1.2 7-bit IMSI_11_12 (MNC) decoding. */
    private fun decodeMnc(raw: Int): String {
        val v = raw + 11
        val d1 = (v / 10) % 10
        val d2 = v % 10
        return "$d1$d2"
    }

    private fun formatLtmOff(off: Int): String {
        val mins = off * 30
        val sign = if (mins >= 0) "+" else "-"
        val abs = if (mins >= 0) mins else -mins
        return "%s%02d:%02d".format(sign, abs / 60, abs % 60)
    }

    private fun formatServiceOption(so: Int): String = SERVICE_OPTIONS[so]?.let { "$so ($it)" } ?: so.toString()
    private fun bool(v: Int): String = if (v != 0) "true" else "false"
    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())

    private const val DTMF_CHARS = "?1234567890*#???"

    private val REG_TYPES = mapOf(
        0 to "Timer-based", 1 to "Power-up", 2 to "Zone-based", 3 to "Power-down",
        4 to "Parameter-change", 5 to "Ordered", 6 to "Distance-based", 7 to "User-zone",
        8 to "Encryption-re-sync",
    )

    private val ORDERS = mapOf(
        0x00 to "Alert", 0x01 to "Alert With Info", 0x02 to "Intercept", 0x03 to "Reorder",
        0x04 to "Abbreviated Alert", 0x05 to "Maintenance", 0x06 to "Unlock", 0x07 to "Retry",
        0x08 to "Release", 0x09 to "Base Station Ack", 0x0A to "Mobile Station Ack",
        0x0B to "Local Control", 0x0C to "Registration Request", 0x0D to "Registration Accepted",
        0x0E to "Registration Rejected", 0x0F to "Service Option Request", 0x10 to "Service Option Response",
        0x11 to "Status Request", 0x12 to "Audit", 0x13 to "Lock Until Power-cycled",
        0x14 to "Maintenance Required", 0x15 to "Release (with reason)", 0x16 to "Parameter Update",
        0x17 to "Connect", 0x18 to "Base Station Challenge", 0x19 to "SLPWN",
    )

    private val SERVICE_OPTIONS = mapOf(
        1 to "Basic Variable Rate Voice (8k)",
        2 to "Mobile Station Loopback (8k)",
        3 to "Enhanced Variable Rate Codec (EVRC)",
        6 to "Short Message Service (Rate Set 1)",
        9 to "Loopback (Rate Set 2)",
        14 to "Short Message Service (Rate Set 2)",
        17 to "High Rate Voice (13k)",
        32 to "Test Data Service Option (TDSO)",
        33 to "High Speed Packet Data",
        54 to "Markov (Rate Set 1)",
        55 to "Loopback (SO55)",
        56 to "EVRC-B",
        68 to "EVRC-B (SO68)",
        70 to "EVRC-WB",
        73 to "EVRC-NW",
    )

    private val INFO_RECORD_TYPES = mapOf(
        0x00 to "Display", 0x01 to "Called Party Number", 0x02 to "Calling Party Number",
        0x03 to "Connected Number", 0x04 to "Signal", 0x05 to "Message Waiting",
        0x06 to "Service Configuration", 0x07 to "Information", 0x0E to "Extended Display",
        0x0F to "Redirecting Number",
    )

    private class Bits(private val bytes: ByteArray, startBit: Int = 0) {
        private var at = startBit
        private val total = bytes.size * 8
        val remaining: Int get() = (total - at).coerceAtLeast(0)

        fun read(count: Int): Int? {
            if (count < 0 || at + count > total) return null
            var v = 0
            repeat(count) {
                val b = bytes[at ushr 3].toInt() and 0xFF
                v = (v shl 1) or ((b ushr (7 - (at and 7))) and 1)
                at++
            }
            return v
        }

        fun readSigned(count: Int): Int? {
            val u = read(count) ?: return null
            val sign = 1 shl (count - 1)
            return if (u and sign != 0) u - (1 shl count) else u
        }

        fun readLong(count: Int): Long? {
            if (count < 0 || at + count > total) return null
            var v = 0L
            repeat(count) {
                val b = bytes[at ushr 3].toInt() and 0xFF
                v = (v shl 1) or ((b ushr (7 - (at and 7))) and 1).toLong()
                at++
            }
            return v
        }

        fun readBytes(count: Int): ByteArray? {
            if (count < 0 || at + count * 8 > total) return null
            return ByteArray(count) { read(8)!!.toByte() }
        }

        fun remainingBytes(): ByteArray {
            val n = remaining / 8
            return if (n <= 0) ByteArray(0) else ByteArray(n) { read(8)!!.toByte() }
        }
    }
}
