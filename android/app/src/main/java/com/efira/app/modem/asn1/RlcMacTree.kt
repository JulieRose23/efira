package com.efira.app.modem.asn1

import com.efira.app.modem.qc.L3

/**
 * Decodes GPRS / EDGE RLC/MAC control messages (TS 44.060 §11.2) from the message type on (the MAC header is consumed
 * by the log): TBF assignments (Packet Uplink and Downlink Assignment, Packet Timeslot Reconfigure), Ack/Nacks in both
 * directions with their measurements and commands, polling, power control and timing advance, paging, releases and
 * rejects, PSI 13. Others get only their header; anything past the described part is hex bits, and a truncated
 * message keeps what was read.
 */
internal object RlcMacTree {
    fun decode(pdu: ByteArray, uplink: Boolean, trace: GsmTrace? = null): AsnNode? {
        if (pdu.isEmpty()) return null
        val f = GsmFields(trace)
        val r = GsmBits(pdu, trace = trace)
        try {
            val type = r.bits(6)
            trace?.named("messageType")
            if (uplink && pdu.size == 1) {
                // An access burst instead of a control block: the acknowledgement's type and CTRL_ACK.
                f.leaf("messageType", L3.PACKET_ACK)
                f.leaf("ctrlAck", r.bits(2))
                return AsnNode("RLC/MAC", null, f.nodes)
            }
            val name = (if (uplink) L3.GPRS_UL else L3.GPRS_DL)[type]
            f.leaf("messageType", "0x%02x".format(type) + (name?.let { " ($it)" } ?: ""))
            if (uplink) up(f, type, r) else down(f, type, r)
        } catch (_: GsmBits.Short) {
            // Truncated: keep what was read.
        }
        return AsnNode("RLC/MAC", null, f.nodes)
    }

    // ── Shared parts ──────────────────────────────────────────────────────

    private val PAGE_MODES = listOf("normal paging", "extended paging", "paging reorganization", "same as before")

    private fun pageMode(f: GsmFields, r: GsmBits) = f.leaf("pageMode", PAGE_MODES[r.bits(2)])

    private fun persistence(f: GsmFields, r: GsmBits) {
        if (r.flag()) f.leaf("persistenceLevel", (1..4).joinToString(", ") { r.bits(4).toString() })
    }

    private fun globalTfi(f: GsmFields, r: GsmBits) {
        f.leaf("globalTfi", if (r.flag()) "downlink TFI ${r.bits(5)}" else "uplink TFI ${r.bits(5)}")
    }

    private fun tlli(f: GsmFields, r: GsmBits, name: String = "tlli") = f.leaf(name, "%08x".format(r.long(32)))

    private fun requestReference(f: GsmFields, r: GsmBits) {
        f.leaf("packetRequestReference", "random access 0x%03x, frame 0x%04x".format(r.bits(11), r.bits(16)))
    }

    /** Packet Timing Advance (§12.12). */
    private fun timingAdvance(f: GsmFields, r: GsmBits) {
        if (r.flag()) f.leaf("timingAdvanceValue", r.bits(6))
        if (r.flag()) {
            f.leaf("timingAdvanceIndex", r.bits(4))
            f.leaf("timingAdvanceTimeslot", r.bits(3))
        }
    }

    /** Global Packet Timing Advance (§12.12a). */
    private fun globalTimingAdvance(f: GsmFields, r: GsmBits) {
        if (r.flag()) f.leaf("timingAdvanceValue", r.bits(6))
        if (r.flag()) {
            f.leaf("uplinkTimingAdvanceIndex", r.bits(4))
            f.leaf("uplinkTimingAdvanceTimeslot", r.bits(3))
        }
        if (r.flag()) {
            f.leaf("downlinkTimingAdvanceIndex", r.bits(4))
            f.leaf("downlinkTimingAdvanceTimeslot", r.bits(3))
        }
    }

    /** Power Control Parameters (§12.13): ALPHA, then GAMMA per timeslot that has one. */
    private fun powerControl(f: GsmFields, r: GsmBits) {
        f.group("powerControlParameters") {
            leaf("alpha", GsmWords.alpha(r.bits(4)))
            for (slot in 0..7) if (r.flag()) leaf("gammaTn$slot", GsmWords.gamma(r.bits(5)))
        }
    }

    /** Frequency Parameters (§12.8). */
    private fun frequencyParameters(f: GsmFields, r: GsmBits) {
        f.group("frequencyParameters") {
            leaf("trainingSequence", r.bits(3))
            when (r.head(2)) {
                0 -> leaf("arfcn", r.bits(10))
                1 -> {
                    leaf("maio", r.bits(6))
                    leaf("maNumber", r.bits(4))
                    if (r.flag()) {
                        leaf("changeMark1", r.bits(2))
                        if (r.flag()) leaf("changeMark2", r.bits(2))
                    }
                }
                2 -> {
                    leaf("maio", r.bits(6))
                    // A full GPRS Mobile Allocation follows: not decoded, so nothing after it can be located.
                    leaf("gprsMobileAllocation", r.hex(r.left))
                }
                else -> {
                    leaf("maio", r.bits(6))
                    leaf("hsn", r.bits(6))
                    val length = r.head(4) + 3
                    val list = ByteArray(length) { r.bits(8).toByte() }
                    val channels = runCatching { GsmRrTree.arfcns(list).second.sorted().joinToString(", ") }.getOrNull()
                    leaf("maFrequencyList", channels ?: GsmWords.hex(list))
                }
            }
        }
    }

    /** Starting frame number (§12.21): absolute (T1', T3, T2) or relative in blocks. */
    private fun startingTime(f: GsmFields, r: GsmBits, name: String = "tbfStartingTime") {
        if (r.flag()) f.leaf(name, "in ${r.bits(13) + 1} blocks") else {
            val t1 = r.bits(5)
            val t3 = r.bits(6)
            val t2 = r.bits(5)
            f.leaf(name, "frame ${51 * Math.floorMod(t3 - t2, 26) + t3 + 51 * 26 * t1} (modulo 42432)")
        }
    }

    /** Uplink timeslots with their USF, with or without power control ALPHA and GAMMAs. */
    private fun usfSlots(f: GsmFields, r: GsmBits) {
        if (!r.flag()) {
            for (slot in 0..7) if (r.flag()) f.leaf("usfTn$slot", r.bits(3))
        } else {
            f.leaf("alpha", GsmWords.alpha(r.bits(4)))
            for (slot in 0..7) if (r.flag()) {
                f.leaf("usfTn$slot", r.bits(3))
                f.leaf("gammaTn$slot", GsmWords.gamma(r.bits(5)))
            }
        }
    }

    private fun p0(f: GsmFields, r: GsmBits, withControlMode: Boolean) {
        if (!r.flag()) return
        f.leaf("p0", "${r.bits(4) * 2} dB")
        if (withControlMode) f.leaf("btsPwrCtrlMode", r.bits(1))
        f.leaf("prMode", r.bits(1))
    }

    /** Ack/Nack Description (§12.3): GPRS, a 64-block window. */
    private fun ackNack(f: GsmFields, r: GsmBits) {
        f.group("ackNackDescription") {
            leaf("finalAckIndication", r.bits(1))
            leaf("startingSequenceNumber", r.bits(7))
            leaf("receivedBlockBitmap", r.hex(64))
        }
    }

    /** EGPRS Ack/Nack Description (§12.3.1), to the message end or over its stated length. */
    private fun egprsAckNack(f: GsmFields, r: GsmBits) {
        f.group("egprsAckNackDescription") {
            val end = if (r.flag()) (r.head(8)).let { r.at + it } else r.at + r.left
            leaf("finalAckIndication", r.bits(1))
            leaf("beginningOfWindow", r.bits(1))
            leaf("endOfWindow", r.bits(1))
            leaf("startingSequenceNumber", r.bits(11))
            if (r.flag()) {
                val length = r.head(7)
                leaf("compressedBitmapStartingColour", r.bits(1))
                leaf("compressedBitmap", r.hex(minOf(length, r.left)))
            }
            val rest = minOf(end - r.at, r.left)
            if (rest > 0) leaf("uncompressedBitmap", r.hex(rest))
        }
    }

    /** Channel Request Description (§12.7): what the phone requests an uplink TBF for. */
    private fun channelRequest(f: GsmFields, r: GsmBits) {
        f.group("channelRequestDescription") {
            leaf("peakThroughputClass", r.bits(4))
            leaf("radioPriority", r.bits(2) + 1)
            leaf("rlcMode", rlcMode(r.bits(1)))
            leaf("llcPduType", if (r.flag()) "not SACK or ACK" else "SACK or ACK")
            leaf("rlcOctetCount", r.bits(16).let { if (it == 0) "open ended" else it.toString() })
        }
    }

    private fun rlcMode(bit: Int) = if (bit == 1) "unacknowledged" else "acknowledged"

    /** Dynamic allocation in a Packet Uplink Assignment (§11.2.29). */
    private fun dynamicAllocation(f: GsmFields, r: GsmBits) {
        f.group("dynamicAllocation") {
            leaf("extendedDynamicAllocation", r.bits(1))
            p0(this, r, withControlMode = false)
            leaf("usfGranularity", if (r.flag()) "four blocks" else "one block")
            if (r.flag()) leaf("uplinkTfiAssignment", r.bits(5))
            if (r.flag()) leaf("rlcDataBlocksGranted", r.bits(8) + 9)
            if (r.flag()) startingTime(this, r)
            usfSlots(this, r)
        }
    }

    // ── Downlink ──────────────────────────────────────────────────────────

    private fun down(f: GsmFields, type: Int, r: GsmBits) {
        pageMode(f, r)
        when (type) {
            0x02 -> {
                persistence(f, r)
                if (!r.flag()) globalTfi(f, r) else {
                    r.skip(1)
                    tlli(f, r)
                }
                if (r.flag()) return rest(f, r)
                f.leaf("macMode", listOf("dynamic allocation", "extended dynamic allocation", "fixed allocation", "fixed allocation, half duplex")[r.bits(2)])
                f.leaf("rlcMode", rlcMode(r.bits(1)))
                f.leaf("controlAck", r.bits(1))
                f.leaf("timeslotAllocation", GsmWords.timeslots(r.bits(8)))
                timingAdvance(f, r)
                p0(f, r, withControlMode = true)
                if (r.flag()) frequencyParameters(f, r)
                if (r.flag()) f.leaf("downlinkTfiAssignment", r.bits(5))
                if (r.flag()) powerControl(f, r)
                if (r.flag()) startingTime(f, r)
                if (r.flag()) {
                    f.group("measurementMapping") {
                        startingTime(this, r, "measurementStartingTime")
                        leaf("measurementInterval", r.bits(5))
                        leaf("measurementBitmap", GsmWords.timeslots(r.bits(8)))
                    }
                }
                // R99 additions: EGPRS.
                if (r.left > 0 && r.flag()) {
                    if (r.flag()) {
                        f.leaf("egprsWindowSize", GsmWords.window(r.bits(5)))
                        f.leaf("linkQualityMeasurementMode", r.bits(2))
                        if (r.flag()) f.leaf("bepPeriod2", r.bits(4))
                    }
                    if (r.flag()) f.leaf("packetExtendedTimingAdvance", r.bits(2))
                }
            }
            0x04 -> {
                address(f, r, withReference = false)
                f.leaf("typeOfAck", if (r.flag()) "RLC/MAC control block" else "four access bursts")
            }
            0x05 -> {
                address(f, r, withReference = true)
                if (r.flag()) return rest(f, r)
                if (r.flag()) {
                    f.group("globalPowerControlParameters") {
                        leaf("alpha", GsmWords.alpha(r.bits(4)))
                        leaf("tAvgW", r.bits(5))
                        leaf("tAvgT", r.bits(5))
                        leaf("pb", "${-2 * r.bits(4)} dB")
                        leaf("pcMeasChan", if (r.flag()) "PDCH" else "BCCH")
                        leaf("intMeasChannelListAvail", r.bits(1))
                        leaf("nAvgI", r.bits(4))
                    }
                }
                if (!r.flag()) {
                    globalTimingAdvance(f, r)
                    powerControl(f, r)
                } else if (!r.flag()) globalTimingAdvance(f, r) else powerControl(f, r)
            }
            0x07 -> {
                r.skip(1)
                globalTfi(f, r)
                if (!r.flag()) {
                    f.leaf("channelCodingCommand", GsmWords.cs(r.bits(2)))
                    globalTimingAdvance(f, r)
                } else {
                    if (r.head(2) != 0) return rest(f, r)
                    if (r.flag()) return rest(f, r)           // COMPACT's reduced MA
                    f.leaf("egprsChannelCodingCommand", GsmWords.mcs(r.bits(4)))
                    f.leaf("resegment", r.bits(1))
                    if (r.flag()) f.leaf("downlinkEgprsWindowSize", GsmWords.window(r.bits(5)))
                    if (r.flag()) f.leaf("uplinkEgprsWindowSize", GsmWords.window(r.bits(5)))
                    f.leaf("linkQualityMeasurementMode", r.bits(2))
                    globalTimingAdvance(f, r)
                    if (r.flag()) f.leaf("packetExtendedTimingAdvance", r.bits(2))
                }
                f.leaf("downlinkRlcMode", rlcMode(r.bits(1)))
                f.leaf("controlAck", r.bits(1))
                if (r.flag()) f.leaf("downlinkTfiAssignment", r.bits(5))
                if (r.flag()) f.leaf("uplinkTfiAssignment", r.bits(5))
                f.leaf("downlinkTimeslotAllocation", GsmWords.timeslots(r.bits(8)))
                if (r.flag()) frequencyParameters(f, r)
                if (!r.flag()) {
                    f.group("dynamicAllocation") {
                        leaf("extendedDynamicAllocation", r.bits(1))
                        p0(this, r, withControlMode = false)
                        leaf("usfGranularity", if (r.flag()) "four blocks" else "one block")
                        if (r.flag()) leaf("rlcDataBlocksGranted", r.bits(8) + 9)
                        if (r.flag()) startingTime(this, r)
                        usfSlots(this, r)
                    }
                } else {
                    f.leaf("allocation", "fixed")
                }
            }
            0x08 -> {
                r.skip(1)
                globalTfi(f, r)
                f.leaf("uplinkRelease", r.bits(1))
                f.leaf("downlinkRelease", r.bits(1))
                f.leaf("tbfReleaseCause", when (val cause = r.bits(4)) {
                    0 -> "normal release"
                    2 -> "abnormal release"
                    else -> cause.toString()
                })
            }
            0x09 -> {
                r.skip(2)
                f.leaf("uplinkTfi", r.bits(5))
                if (!r.flag()) {
                    f.leaf("channelCodingCommand", GsmWords.cs(r.bits(2)))
                    ackNack(f, r)
                    if (r.flag()) tlli(f, r, "contentionResolutionTlli")
                    if (r.flag()) timingAdvance(f, r)
                    if (r.flag()) powerControl(f, r)
                } else {
                    if (r.head(2) != 0) return rest(f, r)
                    f.leaf("egprsChannelCodingCommand", GsmWords.mcs(r.bits(4)))
                    f.leaf("resegment", r.bits(1))
                    f.leaf("preEmptiveTransmission", r.bits(1))
                    f.leaf("prrRetransmissionRequest", r.bits(1))
                    f.leaf("aracRetransmissionRequest", r.bits(1))
                    if (r.flag()) tlli(f, r, "contentionResolutionTlli")
                    f.leaf("tbfEst", r.bits(1))
                    if (r.flag()) timingAdvance(f, r)
                    if (r.flag()) f.leaf("packetExtendedTimingAdvance", r.bits(2))
                    if (r.flag()) powerControl(f, r)
                    if (r.flag()) {
                        val length = r.head(6) + 1
                        f.leaf("extensionBits", r.hex(length))
                    }
                    egprsAckNack(f, r)
                }
            }
            0x0A -> {
                persistence(f, r)
                address(f, r, withReference = true, withTlli = true)
                if (!r.flag()) {
                    f.leaf("channelCodingCommand", GsmWords.cs(r.bits(2)))
                    f.leaf("tlliBlockChannelCoding", if (r.flag()) "as commanded" else "CS-1")
                    timingAdvance(f, r)
                    if (r.flag()) frequencyParameters(f, r)
                    when (r.head(2)) {
                        1 -> dynamicAllocation(f, r)
                        2 -> f.group("singleBlockAllocation") {
                            leaf("timeslot", r.bits(3))
                            if (r.flag()) {
                                leaf("alpha", GsmWords.alpha(r.bits(4)))
                                leaf("gamma", GsmWords.gamma(r.bits(5)))
                            }
                            p0(this, r, withControlMode = true)
                            startingTime(this, r)
                        }
                        3 -> f.leaf("allocation", "fixed")
                        else -> Unit
                    }
                } else {
                    if (r.head(2) != 0) return rest(f, r)
                    if (r.flag()) tlli(f, r, "contentionResolutionTlli")
                    if (r.flag()) return rest(f, r)           // COMPACT's reduced MA
                    f.leaf("egprsChannelCodingCommand", GsmWords.mcs(r.bits(4)))
                    f.leaf("resegment", r.bits(1))
                    f.leaf("egprsWindowSize", GsmWords.window(r.bits(5)))
                    if (r.flag()) {
                        val asked = ArrayList<Int>()
                        do asked += r.bits(4) while (r.flag())
                        f.leaf("accessTechnologiesRequest", asked.joinToString(", "))
                    }
                    f.leaf("aracRetransmissionRequest", r.bits(1))
                    f.leaf("tlliBlockChannelCoding", if (r.flag()) "as commanded" else "MCS-1")
                    if (r.flag()) f.leaf("bepPeriod2", r.bits(4))
                    timingAdvance(f, r)
                    if (r.flag()) f.leaf("packetExtendedTimingAdvance", r.bits(2))
                    if (r.flag()) frequencyParameters(f, r)
                    when (r.head(2)) {
                        1 -> dynamicAllocation(f, r)
                        2 -> f.leaf("allocation", "multi block")
                        3 -> f.leaf("allocation", "fixed")
                        else -> Unit
                    }
                }
            }
            0x21 -> {
                var index = 1
                do {
                    f.group("reject${index++}") {
                        if (!r.flag()) tlli(this, r) else if (!r.flag()) requestReference(this, r) else globalTfi(this, r)
                        if (r.flag()) {
                            val wait = r.bits(8)
                            leaf("waitIndication", if (r.flag()) "${wait * 20} ms" else "$wait s")
                        }
                    }
                } while (r.left > 0 && r.flag() && index <= 8)
            }
            0x22 -> {
                persistence(f, r)
                if (r.flag()) f.leaf("nln", r.bits(2))
                var index = 1
                while (r.left > 0 && r.flag() && index <= 8) {
                    f.group("page${index++}") {
                        val forCall = r.flag()
                        leaf("pagedFor", if (forCall) "an RR connection" else "a TBF")
                        if (!r.flag()) leaf(if (forCall) "tmsi" else "ptmsi", "%08x".format(r.long(32))) else {
                            val length = r.head(4)
                            add(GsmWords.mobileIdentity("mobileIdentity", ByteArray(length) { r.bits(8).toByte() }))
                        }
                        if (forCall) {
                            leaf("channelNeeded", listOf("any channel", "SDCCH", "TCH/F", "TCH/H or TCH/F")[r.bits(2)])
                            if (r.flag()) leaf("emlppPriority", r.bits(3))
                        }
                    }
                }
            }
            0x23 -> if (r.flag()) f.leaf("timeslotsAvailable", GsmWords.timeslots(r.bits(8)))
            0x25 -> persistence(f, r)
            0x37 -> GsmRrTree.si13Body(f, r)
            0x01 -> {
                if (!r.flag()) globalTfi(f, r) else {
                    r.skip(1)
                    tlli(f, r)
                }
                if (!r.flag()) {
                    f.leaf("immediateRel", r.bits(1))
                    f.leaf("arfcn", r.bits(10))
                    val bsic = r.bits(6)
                    f.leaf("bsic", "${bsic shr 3}${bsic and 7}")
                }
                rest(f, r)
            }
            0x03 -> {
                if (!r.flag()) globalTfi(f, r) else {
                    r.skip(1)
                    tlli(f, r)
                }
                f.leaf("pmoIndex", r.bits(3))
                f.leaf("pmoCount", r.bits(3))
                rest(f, r)
            }
            0x0C -> {
                r.skip(1)
                globalTfi(f, r)
                rest(f, r)
            }
            // Packet Serving Cell Data (TS 44.060 §11.2.17a): serving cell SI messages in containers, each with its
            // broadcast channel (PD) and its length here, or a flag that it continues in the next message. A BCCH
            // message is stored without pseudo length, discriminator and skip indicator, so it starts with its type. An
            // SI message (21+ octets) never fits in one message's 19, and segments are not reassembled here.
            0x0D -> {
                r.skip(1)
                globalTfi(f, r)
                r.skip(4)
                val index = r.bits(5)
                f.leaf("containerIndex", index)
                f.group("containers") {
                    var number = 0
                    while (r.left >= 8) {
                        val source = r.head(3)
                        val length = r.head(5)
                        if (length == 0) break
                        // In later messages of the set, the first container finishes one begun earlier.
                        val starts = number > 0 || index == 0
                        group("[${number++}]") {
                            leaf("pd", CONTAINER_SOURCES.getOrElse(source) { "reserved ($source)" })
                            val data = ByteArray(if (length == 31) r.left / 8 else length) { r.bits(8).toByte() }
                            // Skipped when tracing for the anonymised copy: the data bits would be traced as this name.
                            if (!r.traced && starts && source == 0 && data.isNotEmpty()) {
                                val type = data[0].toInt() and 0xFF
                                leaf("messageType", "0x%02x".format(type) + (L3.GSM_RR[type]?.let { " ($it)" } ?: ""))
                            }
                            leaf("containerData", AsnSchema.hex(data) + if (length == 31) " (goes on in the next message)" else if (!starts) " (ends one begun before)" else "")
                        }
                    }
                }
            }
            else -> rest(f, r)
        }
    }

    /** The addressee: a TFI, or before one is assigned, a TLLI, a TQI or the request being answered. */
    private fun address(f: GsmFields, r: GsmBits, withReference: Boolean, withTlli: Boolean = !withReference) {
        if (!r.flag()) return globalTfi(f, r)
        if (!r.flag()) {
            if (withTlli) tlli(f, r) else f.leaf("address", "reserved")
            return
        }
        if (!r.flag()) f.leaf("tqi", "0x%04x".format(r.bits(16))) else if (withReference) requestReference(f, r) else f.leaf("address", "reserved")
    }

    // ── Uplink ────────────────────────────────────────────────────────────

    private fun up(f: GsmFields, type: Int, r: GsmBits) {
        when (type) {
            0x01 -> {
                tlli(f, r)
                f.leaf("ctrlAck", r.bits(2))
            }
            0x02 -> {
                f.leaf("downlinkTfi", r.bits(5))
                ackNack(f, r)
                if (r.flag()) channelRequest(f, r)
                f.group("channelQualityReport") {
                    leaf("cValue", r.bits(6))
                    leaf("rxqual", r.bits(3))
                    leaf("signVar", r.bits(6))
                    for (slot in 0..7) if (r.flag()) leaf("iLevelTn$slot", r.bits(4))
                }
            }
            0x03 -> tlli(f, r)
            0x04 -> {
                tlli(f, r)
                if (r.flag()) f.leaf("psi5ChangeMark", r.bits(2))
                rest(f, r)
            }
            0x05 -> {
                if (r.flag()) f.leaf("accessType", listOf("two phase access", "page response", "cell update", "mobility management procedure")[r.bits(2)])
                if (!r.flag()) globalTfi(f, r) else tlli(f, r)
                if (r.flag()) {
                    // MS Radio Access Capability 2: per access technology, a length in bits and its contents.
                    val technologies = ArrayList<String>()
                    do {
                        val technology = r.head(4)
                        val length = r.head(7)
                        technologies += "${ACCESS_TECHNOLOGIES.getOrElse(technology) { technology.toString() }} ($length bits)"
                        r.skip(length)
                    } while (r.flag())
                    f.leaf("msRadioAccessCapability", technologies.joinToString(", "))
                }
                channelRequest(f, r)
                if (r.flag()) f.leaf("changeMark", r.bits(2))
                f.leaf("cValue", r.bits(6))
                if (r.flag()) f.leaf("signVar", r.bits(6))
                // Interference per timeslot, then R99 additions: EGPRS link quality, PFI, additional radio access
                // capability available, retransmission. Rel-5 and later stay bits. Padding is not read as flags.
                val end = r.paddingStart()
                fun sent() = r.at < end && r.flag()
                for (slot in 0..7) if (sent()) f.leaf("iLevelTn$slot", r.bits(4))
                if (sent()) f.group("additionsR99") {
                    if (r.flag()) {
                        if (r.flag()) {
                            leaf("gmskMeanBep", r.bits(5))
                            leaf("gmskCvBep", r.bits(3))
                        }
                        if (r.flag()) {
                            leaf("pskMeanBep", r.bits(5))
                            leaf("pskCvBep", r.bits(3))
                        }
                    }
                    if (r.flag()) {
                        if (r.flag()) for (slot in 0..7) if (r.flag()) {
                            val psk = r.flag()
                            leaf("${if (psk) "psk" else "gmsk"}MeanBepTn$slot", r.bits(4))
                        }
                        if (r.flag()) for (slot in 0..7) if (r.flag()) leaf("timeslotILevelTn$slot", r.bits(4))
                    }
                    if (r.flag()) leaf("pfi", r.bits(7))
                    leaf("msRacAdditionalInformationAvailable", r.bits(1))
                    leaf("retransmissionOfPrr", r.bits(1))
                }
                rest(f, r)
            }
            // Packet SI Status (§11.2.17b): SI the phone already has, so the network sends the rest.
            0x0D -> {
                globalTfi(f, r)
                f.leaf("bcchChangeMark", r.bits(3))
                f.group("receivedSiMessages") {
                    var index = 0
                    while (r.flag()) group("[${index++}]") {
                        val type = r.bits(8)
                        leaf("siMessageType", "0x%02x".format(type) + (L3.GSM_RR[type]?.let { " ($it)" } ?: ""))
                        val received = r.bits(2)
                        leaf("messRec", MESSAGE_RECEIVED[received])
                        // Multi-instance message: its change mark and, if only some arrived, which.
                        if (received >= 2) leaf("sixChangeMark", r.bits(3))
                        if (received == 2) {
                            val count = r.bits(4)
                            leaf("sixCount", count + 1)
                            val bitmap = r.bits(count + 1)
                            leaf("instancesReceived", (0..count).filter { (bitmap shr it) and 1 == 1 }.joinToString(", ").ifEmpty { "none" })
                        }
                    }
                }
                f.leaf("additionalMsgType", if (r.bits(1) == 1) "more than fit" else "none")
                f.group("receivedUnknownSiMessages") {
                    while (r.flag()) leaf("siMessageType", "0x%02x".format(r.bits(8)))
                }
                f.leaf("additionalUnknownMsgType", if (r.bits(1) == 1) "more than fit" else "none")
                // Rel-6: PS SI support and PS release request flags.
                if (r.left > 0 && r.flag()) {
                    f.leaf("pscsiSupport", r.bits(1))
                    f.leaf("psRelReq", r.bits(1))
                }
                rest(f, r)
            }
            0x08 -> {
                f.leaf("downlinkTfi", r.bits(5))
                f.leaf("msOutOfMemory", r.bits(1))
                if (r.flag()) {
                    f.group("egprsChannelQualityReport") {
                        if (r.flag()) {
                            leaf("gmskMeanBep", r.bits(5))
                            leaf("gmskCvBep", r.bits(3))
                        }
                        if (r.flag()) {
                            leaf("pskMeanBep", r.bits(5))
                            leaf("pskCvBep", r.bits(3))
                        }
                        leaf("cValue", r.bits(6))
                        if (r.flag()) {
                            for (slot in 0..7) if (r.flag()) {
                                val psk = r.flag()
                                leaf("${if (psk) "psk" else "gmsk"}MeanBepTn$slot", r.bits(4))
                            }
                        }
                        if (r.flag()) for (slot in 0..7) if (r.flag()) leaf("iLevelTn$slot", r.bits(4))
                    }
                }
                if (r.flag()) channelRequest(f, r)
                if (r.flag()) f.leaf("pfi", r.bits(7))
                if (r.flag()) {
                    val length = r.head(6) + 1
                    f.leaf("extensionBits", r.hex(length))
                }
                egprsAckNack(f, r)
            }
            else -> rest(f, r)
        }
    }

    /** A Packet Serving Cell Data container (§11.2.17a): broadcast channel (PD), its octets, whether it continues. */
    internal class Container(val pd: Int, val data: ByteArray, val goesOn: Boolean)

    /** A Packet Serving Cell Data's index in its set (CONTAINER_INDEX) and containers; null for other messages. */
    internal fun servingCellData(pdu: ByteArray): Pair<Int, List<Container>>? = try {
        val r = GsmBits(pdu)
        if (r.head(6) != 0x0D) {
            null
        } else {
            // Page mode, one bit, Global TFI, four spare bits.
            r.skip(2 + 1 + 6 + 4)
            val index = r.head(5)
            val containers = ArrayList<Container>()
            while (r.left >= 8) {
                val pd = r.head(3)
                val length = r.head(5)
                if (length == 0) break
                containers += Container(pd, ByteArray(if (length == 31) r.left / 8 else length) { r.head(8).toByte() }, length == 31)
            }
            index to containers
        }
    } catch (_: GsmBits.Short) {
        null
    }

    /** MESS_REC (§11.2.17b): a single-instance message, or a multi-instance one and how many arrived. */
    private val MESSAGE_RECEIVED = listOf("supported but not received", "received", "some instances received", "all instances received")

    /** PD of a Packet Serving Cell Data container (§11.2.17a): the broadcast channel of its message. */
    private val CONTAINER_SOURCES = listOf("BCCH", "PBCCH")

    internal val ACCESS_TECHNOLOGIES = listOf(
        "GSM P", "GSM E", "GSM R", "GSM 1800", "GSM 1900", "GSM 450", "GSM 480", "GSM 850", "GSM 750", "GSM T 380", "GSM T 410", "", "GSM 710", "GSM T 810",
    )

    /** The rest of the message before the padding, as hex bits. */
    private fun rest(f: GsmFields, r: GsmBits) {
        val length = r.paddingStart() - r.at
        // Under an octet of zeros before the padding: an uplink message's own spare bits (§11, "0 bit**"), no content.
        if (length in 1..7 && r.peek(length) == 0) return
        if (length > 0) f.leaf("rest", r.hex(length))
    }
}
