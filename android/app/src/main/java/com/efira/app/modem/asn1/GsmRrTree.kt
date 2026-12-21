package com.efira.app.modem.asn1

import com.efira.app.modem.GsmRr
import com.efira.app.modem.qc.L3

/**
 * GSM RR (TS 44.018) decoder: broadcast (SI 1–6 and 13, channel lists resolved to ARFCNs, rest octets decoded), paging,
 * immediate assignments including packet assignments in their rest octets, and dedicated-channel messages (assignment
 * and handover commands, ciphering, channel release, measurement reports, classmark). Unknown messages and anything
 * past the described part are shown as bytes; a truncated message keeps what was read.
 *
 * Input is as the modem logs store it (L3.kt, SdmDecode): on BCCH and CCCH starting with the L2 pseudo length,
 * elsewhere with the protocol discriminator; a channel request is its single octet, EGPRS's 11 bits two (high first).
 */
internal object GsmRrTree {
    private fun u8(b: ByteArray, at: Int) = GsmWords.u8(b, at)

    /** The message's octets, read in order. */
    private class Octets(val b: ByteArray, var at: Int, private val trace: GsmTrace?) {
        val left: Int get() = b.size - at
        fun u8(): Int = head().also { trace?.value((at - 1) * 8, 8) }

        /** A structural octet: an IEI or a length. */
        fun head(): Int = GsmWords.u8(b, at).also {
            at++
            trace?.end(at * 8)
        }
        fun take(n: Int): ByteArray = passed(n).also { trace?.value((at - n) * 8, n * 8) }
        fun lv(): ByteArray = take(head())
        private fun passed(n: Int): ByteArray {
            if (n < 0 || at + n > b.size) throw GsmBits.Short()
            return b.copyOfRange(at, at + n).also { at += n }
        }

        /** A bit reader over the next [n] octets. */
        fun part(n: Int): GsmBits = GsmBits(b.copyOf(at + n), at, trace).also { passed(n) }

        /** A bit reader from here to the end (rest octets). */
        fun bits(): GsmBits = GsmBits(b, at, trace)

        /** Whether field positions are being traced (for the anonymised copy). */
        val traced: Boolean get() = trace != null
    }

    fun decode(pdu: ByteArray, channel: String?, uplink: Boolean?, trace: GsmTrace? = null): AsnNode? {
        if (pdu.isEmpty()) return null
        val fields = GsmFields(trace)
        try {
            if (channel == "RACH" && pdu.size == 2) {
                trace?.end(16)
                packetChannelRequest(fields, (u8(pdu, 0) shl 8) or u8(pdu, 1))
                return AsnNode("RR", null, fields.nodes)
            }
            if (channel == "RACH" || (pdu.size == 1 && uplink == true)) {
                trace?.end(8)
                channelRequest(fields, u8(pdu, 0))
                return AsnNode("RR", null, fields.nodes)
            }
            var at = 0
            // BCCH and CCCH always have it (a MediaTek modem's first octet may be malformed: "08" before an SI 3).
            if (pdu.size >= 3 && (u8(pdu, 0) and 3 == 1 || channel == "BCCH" || channel == "CCCH") && u8(pdu, 1) and 0x0F == 6) {
                fields.leaf("l2PseudoLength", u8(pdu, 0) shr 2)
                at = 1
            } else if (pdu.size < 2 || u8(pdu, 0) and 0x0F != 6) {
                return null
            }
            val type = u8(pdu, at + 1)
            fields.leaf("protocolDiscriminator", "radio resources management")
            fields.leaf("messageType", "0x%02x".format(type) + (L3.GSM_RR[type]?.let { " ($it)" } ?: ""))
            trace?.end((at + 2) * 8)
            body(fields, type, Octets(pdu, at + 2, trace))
        } catch (_: GsmBits.Short) {
            // Truncated: keep what was read.
        } catch (_: IndexOutOfBoundsException) {
        }
        return AsnNode("RR", null, fields.nodes)
    }

    private fun body(f: GsmFields, type: Int, o: Octets) {
        when (type) {
            0x19 -> {
                frequencyList(f, "cellChannelDescription", o.take(16), neighbours = false)
                rachControl(f, o.take(3))
                val r = o.bits()
                f.group("si1RestOctets") {
                    if (r.lh()) leaf("nchPosition", r.bits(5))
                    leaf("bandIndicator", if (r.lh()) "1900" else "1800")
                }
            }
            0x1A -> {
                frequencyList(f, "bcchFrequencyList", o.take(16), neighbours = true)
                f.leaf("nccPermitted", nccs(o.u8()))
                rachControl(f, o.take(3))
            }
            0x02 -> {
                frequencyList(f, "extendedBcchFrequencyList", o.take(16), neighbours = true)
                rachControl(f, o.take(3))
            }
            0x03 -> {
                frequencyList(f, "extendedBcchFrequencyList", o.take(16), neighbours = true)
                si2terRest(f, o)
            }
            0x05, 0x06, 0x1D -> frequencyList(f, "bcchFrequencyList", o.take(16), neighbours = true)
            0x07 -> si2quater(f, o)
            0x1B -> si3(f, o)
            0x1C -> si4(f, o)
            0x1E -> {
                f.leaf("cellIdentity", (o.u8() shl 8) or o.u8())
                f.leaf("locationAreaIdentification", lai(o.take(5)))
                cellOptions(f, o.u8())
                f.leaf("nccPermitted", nccs(o.u8()))
                si6Rest(f, o)
            }
            0x00 -> f.group("si13RestOctets") { si13(this, o.bits()) }
            0x21 -> {
                val head = o.u8()
                pageHead(f, head)
                f.leaf("channelNeeded2", CHANNELS_NEEDED[(head shr 6) and 3])
                f.add(GsmWords.mobileIdentity("mobileIdentity1", o.lv()))
                if (o.left > 1 && u8(o.b, o.at) == 0x17) {
                    o.head()
                    f.add(GsmWords.mobileIdentity("mobileIdentity2", o.lv()))
                }
                val r = o.bits()
                f.group("p1RestOctets") {
                    if (r.lh()) {
                        leaf("nlnPch", r.bits(2))
                        leaf("nlnStatus", r.bits(1))
                    }
                    if (r.lh()) leaf("priority1", r.bits(3))
                    if (r.lh()) leaf("priority2", r.bits(3))
                    if (r.lh()) return@group                // a group call's information: not walked
                    leaf("packetPageIndication1", if (r.lh()) "packet paging" else "paging for RR connection")
                    leaf("packetPageIndication2", if (r.lh()) "packet paging" else "paging for RR connection")
                }
            }
            0x22 -> {
                val head = o.u8()
                pageHead(f, head)
                f.leaf("channelNeeded2", CHANNELS_NEEDED[(head shr 6) and 3])
                f.leaf("tmsi1", GsmWords.hex(o.take(4)))
                f.leaf("tmsi2", GsmWords.hex(o.take(4)))
                if (o.left > 1 && u8(o.b, o.at) == 0x17) {
                    o.head()
                    f.add(GsmWords.mobileIdentity("mobileIdentity3", o.lv()))
                }
                val r = o.bits()
                f.group("p2RestOctets") {
                    if (r.lh()) leaf("channelNeeded3", CHANNELS_NEEDED[r.bits(2)])
                    if (r.lh()) {
                        leaf("nlnPch", r.bits(2))
                        leaf("nlnStatus", r.bits(1))
                    }
                    for (index in 1..3) if (r.lh()) leaf("priority$index", r.bits(3))
                    if (r.lh()) leaf("packetPageIndication3", if (r.flag()) "packet paging" else "paging for RR connection")
                }
            }
            0x24 -> {
                val head = o.u8()
                pageHead(f, head)
                f.leaf("channelNeeded2", CHANNELS_NEEDED[(head shr 6) and 3])
                for (index in 1..4) f.leaf("tmsi$index", GsmWords.hex(o.take(4)))
                val r = o.bits()
                f.group("p3RestOctets") {
                    if (r.lh()) {
                        leaf("channelNeeded3", CHANNELS_NEEDED[r.bits(2)])
                        leaf("channelNeeded4", CHANNELS_NEEDED[r.bits(2)])
                    }
                    if (r.lh()) {
                        leaf("nlnPch", r.bits(2))
                        leaf("nlnStatus", r.bits(1))
                    }
                    for (index in 1..4) if (r.lh()) leaf("priority$index", r.bits(3))
                }
            }
            0x3F -> immediateAssignment(f, o)
            0x39 -> {
                f.leaf("pageMode", PAGE_MODES[o.u8() and 3])
                for (index in 1..2) {
                    f.group("assignment$index") {
                        channelDescription(this, "channelDescription", o.take(3))
                        requestReference(this, o.take(3))
                        leaf("timingAdvance", o.u8() and 0x3F)
                    }
                }
                f.leaf("mobileAllocation", GsmWords.hex(o.lv()).ifEmpty { "none" })
                options(f, o)
            }
            0x3A -> {
                f.leaf("pageMode", PAGE_MODES[o.u8() and 3])
                for (index in 1..4) {
                    f.group("reject$index") {
                        requestReference(this, o.take(3))
                        leaf("waitIndication", "${o.u8()} s")
                    }
                }
                remainder(f, o, "iarRestOctets", padding = true)
            }
            0x0D, 0x29, 0x2F, 0x2C, 0x28, 0x12 -> {
                f.leaf("rrCause", rrCause(o.u8()))
                options(f, o)
            }
            0x35 -> {
                val octet = o.u8()
                cipherMode(f, octet and 0x0F)
                f.leaf("cipherResponse", if (octet and 0x10 != 0) "IMEISV shall be included" else "IMEISV shall not be included")
            }
            0x32 -> options(f, o)
            0x16 -> {
                classmark2(f, o.lv())
                options(f, o)
            }
            0x2E -> {
                channelDescription(f, "descriptionOfFirstChannelAfterTime", o.take(3))
                f.leaf("powerLevel", o.u8() and 0x1F)
                options(f, o)
            }
            0x2B -> {
                val cell = o.take(2)
                f.group("cellDescription") {
                    leaf("ncc", (u8(cell, 0) shr 3) and 7)
                    leaf("bcc", u8(cell, 0) and 7)
                    leaf("bcchArfcn", ((u8(cell, 0) shr 6) shl 8) or u8(cell, 1))
                }
                channelDescription(f, "descriptionOfFirstChannelAfterTime", o.take(3))
                f.leaf("handoverReference", o.u8())
                val power = o.u8()
                f.leaf("powerLevel", power and 0x1F)
                f.leaf("accessTypeControl", if (power and 0x80 != 0) "access bursts optional" else "access bursts mandatory")
                options(f, o)
            }
            0x10, 0x17 -> {
                channelDescription(f, "channelDescription", o.take(3))
                f.leaf("channelMode", channelMode(o.u8()))
                options(f, o)
            }
            0x15 -> measurementResults(f, o.part(16))
            0x27 -> {
                f.leaf("cipheringKeySequenceNumber", (o.u8() and 7).let { if (it == 7) "no key" else it.toString() })
                classmark2(f, o.lv())
                f.add(GsmWords.mobileIdentity("mobileIdentity", o.lv()))
            }
            0x34 -> {
                f.leaf("tlli", GsmWords.hex(o.take(4)))
                val area = o.take(6)
                f.leaf("routingAreaIdentification", "${lai(area)} RAC ${u8(area, 5)}")
                f.leaf("suspensionCause", o.u8())
            }
            0x2D -> f.leaf("timingAdvance", o.u8() and 0x3F)
            0x13 -> options(f, o)
            else -> remainder(f, o, "contents")
        }
    }

    // ── Values ────────────────────────────────────────────────────────────

    private val PAGE_MODES = listOf("normal paging", "extended paging", "paging reorganization", "same as before")
    private val CHANNELS_NEEDED = listOf("any channel", "SDCCH", "TCH/F", "TCH/H or TCH/F")

    private fun pageHead(f: GsmFields, head: Int) {
        f.leaf("pageMode", PAGE_MODES[head and 3])
        f.leaf("channelNeeded1", CHANNELS_NEEDED[(head shr 4) and 3])
    }

    private fun lai(b: ByteArray): String = "${GsmWords.plmn(b, 0)} LAC ${(u8(b, 3) shl 8) or u8(b, 4)}"

    private fun nccs(map: Int): String = (0..7).filter { map and (1 shl it) != 0 }.joinToString(", ").ifEmpty { "none" }

    /** The rest of the message as bytes; with [padding], nothing if it is only 0x2B filler. */
    private fun remainder(f: GsmFields, o: Octets, name: String, padding: Boolean = false) {
        if (o.left <= 0) return
        val bytes = o.take(o.left)
        if (padding && bytes.all { it.toInt() and 0xFF == 0x2B }) return
        f.leaf(name, GsmWords.hex(bytes))
    }

    private fun rrCause(code: Int): String = RR_CAUSES[code]?.let { "$code ($it)" } ?: code.toString()

    private val RR_CAUSES = mapOf(
        0 to "normal event", 1 to "abnormal release, unspecified", 2 to "abnormal release, channel unacceptable",
        3 to "abnormal release, timer expired", 4 to "abnormal release, no activity on the radio path", 5 to "pre-emptive release",
        6 to "UTRAN configuration unknown", 8 to "handover impossible, timing advance out of range", 9 to "channel mode unacceptable",
        10 to "frequency not implemented", 11 to "originator or talker leaving group call area", 12 to "lower layer failure",
        0x41 to "call already cleared", 0x5F to "semantically incorrect message", 0x60 to "invalid mandatory information",
        0x61 to "message type non-existent or not implemented", 0x62 to "message type not compatible with protocol state",
        0x64 to "conditional IE error", 0x65 to "no cell allocation available", 0x6F to "protocol error unspecified",
    )

    /** The channel mode (§10.5.2.6). */
    private fun channelMode(mode: Int): String = when (mode) {
        0x00 -> "signalling only"
        0x01 -> "speech version 1"
        0x21 -> "speech version 2"
        0x41 -> "speech version 3"
        0x81 -> "speech version 4"
        0x82 -> "speech version 5"
        0x83 -> "speech version 6"
        else -> "0x%02x".format(mode)
    }

    private fun cipherMode(f: GsmFields, half: Int) {
        f.leaf("cipherModeSetting", if (half and 1 == 0) "no ciphering" else "start ciphering, A5/${((half shr 1) and 7) + 1}")
    }

    /** Mobile Station Classmark 2 (TS 24.008 §10.5.1.6), decoded by NasCapabilities. */
    private fun classmark2(f: GsmFields, b: ByteArray) = f.add(NasCapabilities.classmark2("mobileStationClassmark2", b))

    /**
     * Channel description (§10.5.2.5, 5a): channel type and subchannel, timeslot, training sequence, and either one
     * ARFCN or MAIO and HSN when hopping.
     */
    private fun channelDescription(f: GsmFields, name: String, b: ByteArray) {
        f.group(name) {
            val kind = u8(b, 0) shr 3
            leaf("channelType", when {
                kind == 1 -> "TCH/F + ACCHs"
                kind shr 1 == 1 -> "TCH/H + ACCHs, subchannel ${kind and 1}"
                kind shr 2 == 1 -> "SDCCH/4 + SACCH/C4, subchannel ${kind and 3}"
                kind shr 3 == 1 -> "SDCCH/8 + SACCH/C8, subchannel ${kind and 7}"
                else -> "0x%02x".format(kind)
            })
            leaf("timeslot", u8(b, 0) and 7)
            leaf("trainingSequence", u8(b, 1) shr 5)
            if (u8(b, 1) and 0x10 != 0) {
                leaf("maio", ((u8(b, 1) and 0x0F) shl 2) or (u8(b, 2) shr 6))
                leaf("hsn", u8(b, 2) and 0x3F)
            } else {
                leaf("arfcn", ((u8(b, 1) and 3) shl 8) or u8(b, 2))
            }
        }
    }

    /** Packet channel description (§10.5.2.25a): like a channel description, plus indirect hopping encoding. */
    private fun packetChannelDescription(f: GsmFields, r: GsmBits) {
        f.group("packetChannelDescription") {
            r.skip(5)
            leaf("timeslot", r.bits(3))
            leaf("trainingSequence", r.bits(3))
            if (r.flag()) {
                leaf("maio", r.bits(6))
                leaf("hsn", r.bits(6))
            } else if (r.flag()) {
                r.skip(1)
                leaf("maio", r.bits(6))
                leaf("maNumber", if (r.flag()) 15 else 14)
                if (r.flag()) leaf("changeMark1", r.bits(2))
            } else {
                r.skip(1)
                leaf("arfcn", r.bits(10))
            }
        }
    }

    /** Request reference (§10.5.2.30): the channel request's 8 bits and the frame it was received in. */
    private fun requestReference(f: GsmFields, b: ByteArray) {
        f.group("requestReference") {
            leaf("randomAccess", "0x%02x".format(u8(b, 0)))
            val t1 = u8(b, 1) shr 3
            val t3 = ((u8(b, 1) and 7) shl 3) or (u8(b, 2) shr 5)
            val t2 = u8(b, 2) and 0x1F
            leaf("frameNumber", 51 * Math.floorMod(t3 - t2, 26) + t3 + 51 * 26 * t1)
        }
    }

    /** RACH control parameters (§10.5.2.29). */
    private fun rachControl(f: GsmFields, b: ByteArray) {
        f.group("rachControlParameters") {
            leaf("maxRetransmissions", intArrayOf(1, 2, 4, 7)[u8(b, 0) shr 6])
            leaf("txInteger", intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 16, 20, 25, 32, 50)[(u8(b, 0) shr 2) and 0x0F])
            leaf("cellBarAccess", if (u8(b, 0) and 2 != 0) "barred" else "not barred")
            leaf("callReestablishment", if (u8(b, 0) and 1 != 0) "not allowed" else "allowed")
            val classes = (u8(b, 1) shl 8) or u8(b, 2)
            leaf("emergencyCalls", if (classes and 0x0400 != 0) "special access classes only" else "allowed to all")
            leaf("barredAccessClasses", (0..15).filter { it != 10 && classes and (1 shl it) != 0 }.joinToString(", ").ifEmpty { "none" })
        }
    }

    /** Cell options (§10.5.2.3). */
    private fun cellOptions(f: GsmFields, octet: Int) {
        f.group("cellOptions") {
            leaf("pwrc", (octet shr 6) and 1)
            leaf("dtx", listOf("may be used", "shall be used", "shall not be used", "reserved")[(octet shr 4) and 3])
            leaf("radioLinkTimeout", ((octet and 0x0F) + 1) * 4)
        }
    }

    /** Cell selection parameters (§10.5.2.4). */
    private fun cellSelection(f: GsmFields, b: ByteArray) {
        f.group("cellSelectionParameters") {
            leaf("cellReselectHysteresis", "${(u8(b, 0) shr 5) * 2} dB")
            leaf("msTxpwrMaxCch", u8(b, 0) and 0x1F)
            leaf("acs", u8(b, 1) shr 7)
            leaf("neci", (u8(b, 1) shr 6) and 1)
            leaf("rxlevAccessMin", "${-110 + (u8(b, 1) and 0x3F)} dBm")
        }
    }

    // ── Channel lists ─────────────────────────────────────────────────────

    /**
     * Cell channel description, neighbour cell description or frequency list (§10.5.2.1b, 22, 13): up to 16 octets in
     * one of six formats, resolved to ARFCNs. A neighbour list's first octet also carries BA-IND and EXT-IND (continued
     * in another message).
     */
    private fun frequencyList(f: GsmFields, name: String, b: ByteArray, neighbours: Boolean) {
        f.group(name) {
            if (b.isEmpty()) return@group
            if (neighbours) {
                leaf("extInd", (u8(b, 0) shr 5) and 1)
                leaf("baInd", (u8(b, 0) shr 4) and 1)
            }
            val (format, list) = arfcns(b)
            leaf("format", format)
            leaf("count", list.size)
            leaf("arfcns", list.sorted().joinToString(", ").ifEmpty { "none" })
        }
    }

    /** ARFCNs of a list and its format name (Annex J for range formats). */
    fun arfcns(b: ByteArray): Pair<String, List<Int>> {
        val first = u8(b, 0)
        if (first and 0xC0 == 0) {
            // Bit map 0: ARFCN 124 … 1, from the first octet's low four bits down to the last octet's lowest bit.
            val base = (16 - b.size) * 8
            return "bit map 0" to (1..124).filter { n ->
                val position = 128 - n - base
                position >= 0 && u8(b, position / 8) and (0x80 shr (position % 8)) != 0
            }
        }
        val r = GsmBits(b)
        if (first and 0xC8 == 0x80) {
            r.skip(5)
            val zero = r.flag()
            val values = ranged(widths(r, 10), 1024)
            return "1024 range" to (if (zero) listOf(0) else emptyList()) + values
        }
        val (title, width, range) = when (first and 0xCE) {
            0x88 -> Triple("512 range", 9, 512)
            0x8A -> Triple("256 range", 8, 256)
            0x8C -> Triple("128 range", 7, 128)
            0x8E -> Triple("variable bit map", 0, 0)
            else -> return "reserved" to emptyList()
        }
        r.skip(7)
        val origin = r.bits(10)
        if (range == 0) {
            val out = arrayListOf(origin)
            var n = 1
            while (r.left > 0) {
                if (r.flag()) out += (origin + n) % 1024
                n++
            }
            return title to out
        }
        return title to listOf(origin) + ranged(widths(r, width), range).map { (origin + it) % 1024 }
    }

    /** W(1), W(2) … of a range format: [first] bits for W(1), one bit fewer each time the index doubles. */
    private fun widths(r: GsmBits, first: Int): List<Int> {
        val out = ArrayList<Int>()
        var index = 1
        while (true) {
            val width = first - (31 - Integer.numberOfLeadingZeros(index))
            if (width <= 0 || r.left < width) break
            out += r.bits(width)
            index++
        }
        return out
    }

    /** Values encoded by a range format's W(i) (TS 44.018 Annex J.5); W = 0 ends the list. */
    private fun ranged(w: List<Int>, range: Int): List<Int> {
        val out = ArrayList<Int>()
        for (k in 1..w.size) {
            if (w[k - 1] == 0) break
            var index = k
            var j = Integer.highestOneBit(index)
            var n = w[index - 1]
            while (index > 1) {
                if (2 * index < 3 * j) {
                    index -= j / 2
                    n = Math.floorMod(n + w[index - 1] - range / j - 1, 2 * range / j - 1) + 1
                } else {
                    index -= j
                    n = Math.floorMod(n + w[index - 1] - 1, 2 * range / j - 1) + 1
                }
                j /= 2
            }
            out += n
        }
        return out
    }

    // ── Broadcast ─────────────────────────────────────────────────────────

    /** Optional selection parameters, power offset and GPRS indicator at the start of SI 3 and SI 4 rest octets. */
    private fun selectionRest(f: GsmFields, r: GsmBits, si3: Boolean) {
        if (r.lh()) {
            f.leaf("cellBarQualify", r.bits(1))
            f.leaf("cellReselectOffset", "${r.bits(6) * 2} dB")
            f.leaf("temporaryOffset", r.bits(3).let { if (it == 7) "infinity" else "${it * 10} dB" })
            f.leaf("penaltyTime", r.bits(5).let { if (it == 31) "31 (the offset is subtracted)" else "${(it + 1) * 20} s" })
        }
        if (r.lh()) f.leaf("powerOffset", "${r.bits(2) * 2} dB")
        if (si3) {
            f.leaf("si2terIndicator", if (r.lh()) "available" else "not available")
            f.leaf("earlyClassmarkSending", if (r.lh()) "allowed" else "forbidden")
            if (r.lh()) f.leaf("schedulingWhere", r.bits(3))
        }
        if (r.lh()) {
            f.leaf("gprsRaColour", r.bits(3))
            f.leaf("si13Position", if (r.flag()) "BCCH Ext" else "BCCH Norm")
        }
        if (si3) {
            f.leaf("early3gClassmarkSending", if (r.lh()) "as early classmark sending" else "not sent")
            if (r.lh()) f.leaf("si2quaterPosition", if (r.flag()) "BCCH Ext" else "BCCH Norm")
        }
    }

    private fun si3(f: GsmFields, o: Octets) {
        f.leaf("cellIdentity", (o.u8() shl 8) or o.u8())
        f.leaf("locationAreaIdentification", lai(o.take(5)))
        val control = o.take(3)
        f.group("controlChannelDescription") {
            leaf("mscRelease", if (u8(control, 0) and 0x80 != 0) "R99 or later" else "R98 or older")
            leaf("attachDetach", if (u8(control, 0) and 0x40 != 0) "allowed" else "not allowed")
            leaf("bsAgBlksRes", (u8(control, 0) shr 3) and 7)
            leaf("ccchConf", u8(control, 0) and 7)
            leaf("bsPaMfrms", (u8(control, 1) and 7) + 2)
            leaf("t3212", u8(control, 2).let { if (it == 0) "off" else "${it * 6} min" })
        }
        cellOptions(f, o.u8())
        cellSelection(f, o.take(2))
        rachControl(f, o.take(3))
        val r = o.bits()
        f.group("si3RestOctets") { selectionRest(this, r, si3 = true) }
    }

    /**
     * SI 2ter rest octets (TS 44.018 §10.5.2.33a): instance and count, a 3G FDD and TDD frequency, 3G search and
     * offsets, Rel-5 minimum quality. Filler only (immediate L, as most cells send) shows nothing. The anonymised copy
     * overwrites them with filler.
     */
    private fun si2terRest(f: GsmFields, o: Octets) {
        if (o.traced) return remainder(f, o, "si2terRestOctets")
        val r = o.bits()
        if (!r.lh()) return
        f.group("si2terRestOctets") {
            try {
                leaf("mpChangeMark", r.bits(1))
                leaf("changeMark3g", r.bits(1))
                leaf("index", r.bits(3))
                leaf("count", r.bits(3))
                for (mode in listOf("Fdd", "Tdd")) {
                    if (r.flag()) group("utran${mode}Description") {
                        // Two bits used by earlier versions, now reserved.
                        r.head(2)
                        leaf("uarfcn", r.bits(14))
                        if (r.flag()) leaf("bandwidth", r.bits(3))
                    }
                }
                if (r.flag()) group("measurementParameters3g") {
                    leaf("qsearchI", qsearch(r.bits(4)))
                    if (r.flag()) {
                        leaf("fddQoffset", r.bits(4).let { if (it == 0) "always" else "${-28 + 4 * (it - 1)} dB" })
                        leaf("fddQmin", "${FDD_QMIN[r.bits(3)]} dB")
                    }
                    if (r.flag()) leaf("tddQoffset", r.bits(4))
                }
                if (r.lh() && r.flag()) group("additionalMeasurementParameters3g") {
                    leaf("fddQminOffset", "${r.bits(3) * 2} dB")
                    leaf("fddRscpMin", "${-114 + 2 * r.bits(4)} dBm")
                }
            } catch (_: GsmBits.Short) {
                // The rest octets end here.
            }
        }
    }

    /**
     * SI 6 rest octets (TS 44.018 §10.5.2.35a): PCH and NCH info, VBS/VGCS options, DTM (RAC and max LAPDm frames),
     * band indicator, GPRS MS_TXPWR_MAX_CCH, MBMS, AMR. The anonymised copy overwrites them with filler.
     */
    private fun si6Rest(f: GsmFields, o: Octets) {
        if (o.traced) return remainder(f, o, "si6RestOctets")
        val r = o.bits()
        f.group("si6RestOctets") {
            try {
                if (r.lh()) {
                    leaf("pagingChannelRestructuring", r.bits(1))
                    leaf("nlnSacch", r.bits(2))
                    if (r.flag()) leaf("callPriority", r.bits(3))
                    leaf("nlnStatusSacch", r.bits(1))
                }
                if (r.lh()) {
                    leaf("vbsVgcsInbandNotifications", r.bits(1))
                    leaf("vbsVgcsInbandPagings", r.bits(1))
                }
                if (r.lh()) {
                    leaf("dtmSupport", "supported")
                    leaf("rac", r.bits(8))
                    leaf("maxLapdm", "up to ${r.bits(3) + 5} LAPDm frames")
                } else {
                    leaf("dtmSupport", "not supported")
                }
                leaf("bandIndicator", if (r.lh()) "1900" else "1800")
                if (r.lh()) leaf("gprsMsTxpwrMaxCch", r.bits(5))
                if (r.lh()) {
                    leaf("dedicatedModeMbmsNotification", r.bits(1))
                    leaf("mnciSupport", r.bits(1))
                }
                if (r.lh() && r.flag()) leaf("amrConfiguration", r.bits(4))
            } catch (_: GsmBits.Short) {
                // The rest octets end here.
            }
        }
    }

    private fun si4(f: GsmFields, o: Octets) {
        f.leaf("locationAreaIdentification", lai(o.take(5)))
        cellSelection(f, o.take(2))
        rachControl(f, o.take(3))
        if (o.left > 3 && u8(o.b, o.at) == 0x64) {
            o.head()
            channelDescription(f, "cbchChannelDescription", o.take(3))
        }
        if (o.left > 1 && u8(o.b, o.at) == 0x72) {
            o.head()
            f.leaf("cbchMobileAllocation", GsmWords.hex(o.lv()))
        }
        val r = o.bits()
        f.group("si4RestOctets") { selectionRest(this, r, si3 = false) }
    }

    /**
     * SI 2quater rest octets (TS 44.018 §10.5.2.33b): instance and count, then this instance's content: 2G and GPRS
     * measurement and reporting parameters, 3G neighbours (UARFCN and scrambling codes), 3G search parameters, and from
     * Rel-8 the 2G/3G/LTE reselection priorities with LTE neighbour frequencies, thresholds and not-allowed cells. A
     * part that is truncated, or in a form not decoded here, keeps what was read.
     */
    private fun si2quater(f: GsmFields, o: Octets) {
        val r = o.bits()
        f.group("si2quaterRestOctets") {
            // The anonymised copy keeps the instance number and overwrites the rest with filler: masking field by field
            // would change which fields the masked presence bits announce.
            if (o.traced) {
                leaf("baInd", r.bits(1))
                leaf("baInd3g", r.bits(1))
                leaf("mpChangeMark", r.bits(1))
                leaf("index", r.bits(4))
                leaf("count", r.bits(4))
                leaf("bytes", GsmWords.hex(o.b.copyOfRange(o.at, o.b.size)))
                return@group
            }
            try {
                si2quaterRest(this, r)
            } catch (_: GsmBits.Short) {
                // The instance ends here.
            }
        }
    }

    private fun si2quaterRest(f: GsmFields, r: GsmBits) {
        f.leaf("baInd", r.bits(1))
        f.leaf("baInd3g", r.bits(1))
        f.leaf("mpChangeMark", r.bits(1))
        f.leaf("index", r.bits(4))
        f.leaf("count", r.bits(4))
        if (r.flag()) f.group("measurementParameters") {
            leaf("reportType", if (r.flag()) "normal" else "enhanced")
            leaf("servingBandReporting", r.bits(2))
        }
        if (r.flag()) f.group("gprsRealTimeDifference") {
            if (r.flag()) leaf("rtd6", realTimeDifferences(r, 6))
            if (r.flag()) leaf("rtd12", realTimeDifferences(r, 12))
        }
        if (r.flag()) f.group("gprsBsic") {
            if (r.flag()) leaf("baIndexStart", r.bits(5))
            val first = r.bits(6)
            val bsics = arrayListOf(first)
            repeat(r.bits(7)) {
                r.skip(1)
                bsics += r.bits(6)
            }
            leaf("bsics", bsics.joinToString(", "))
        }
        if (r.flag()) f.group("gprsReportPriority") {
            val count = r.bits(7)
            leaf("highPriorityCells", (0 until count).filter { r.flag() }.joinToString(", ").ifEmpty { "none" })
        }
        if (r.flag()) f.group("gprsMeasurementParameters") {
            leaf("reportType", if (r.flag()) "normal" else "enhanced")
            leaf("reportingRate", if (r.flag()) "reduced" else "normal")
            leaf("invalidBsicReporting", if (r.flag()) "allowed" else "not allowed")
            if (r.flag()) leaf("multibandReporting", r.bits(2))
            if (r.flag()) leaf("servingBandReporting", r.bits(2))
            leaf("scaleOrd", listOf("+0 dB", "+10 dB", "automatic", "reserved")[r.bits(2)])
            for (band in listOf("900", "1800", "400", "1900", "850")) if (r.flag()) {
                leaf("reportingOffset$band", r.bits(3))
                leaf("reportingThreshold$band", r.bits(3))
            }
        }
        if (r.flag()) f.group("ncMeasurementParameters") {
            leaf("networkControlOrder", listOf("NC0", "NC1", "NC2", "NC0")[r.bits(2)])
            if (r.flag()) {
                leaf("ncNonDrxPeriod", r.bits(3))
                leaf("ncReportingPeriodI", r.bits(3))
                leaf("ncReportingPeriodT", r.bits(3))
            }
        }
        if (r.flag()) f.group("extension") {
            // Length first, then the Rel-4 content: cells supporting cell change notification.
            val length = r.bits(8) + 1
            val end = r.at + length
            if (r.flag()) {
                val count = r.bits(7)
                leaf("ccnSupported", (0 until count).filter { r.flag() }.joinToString(", ").ifEmpty { "none" })
            }
            if (r.at < end) r.skip(end - r.at)
        }
        if (r.flag()) f.group("neighbourCells3g") {
            if (r.flag()) leaf("indexStart3g", r.bits(7))
            if (r.flag()) leaf("absoluteIndexStartEmr", r.bits(7))
            if (r.flag()) group("utranFdd") {
                if (r.flag()) leaf("bandwidthFdd", r.bits(3))
                var index = 0
                while (r.flag()) {
                    // The older FDD_ARFCN_INDEX form is not decoded: the description ends here.
                    if (r.flag()) throw GsmBits.Short()
                    val uarfcn = r.bits(14)
                    val zero = r.flag()
                    val codes = scramblingCodes(r, r.bits(5), zero)
                    group("[${index++}]") {
                        leaf("uarfcn", uarfcn)
                        leaf("scramblingCodes", codes.joinToString(", ").ifEmpty { "none" })
                    }
                }
            }
            if (r.flag()) group("utranTdd") {
                if (r.flag()) leaf("bandwidthTdd", r.bits(3))
                var index = 0
                while (r.flag()) {
                    if (r.flag()) throw GsmBits.Short()
                    val uarfcn = r.bits(14)
                    r.skip(1)
                    val cells = r.bits(5)
                    r.skip(TDD_CELL_BITS.getOrElse(cells) { 0 })
                    group("[${index++}]") {
                        leaf("uarfcn", uarfcn)
                        leaf("cells", cells)
                    }
                }
            }
        }
        if (r.flag()) f.group("measurementParameters3g") {
            leaf("qsearchI", qsearch(r.bits(4)))
            leaf("qsearchCInitial", if (r.flag()) "always" else "Qsearch_I")
            if (r.flag()) {
                leaf("fddQoffset", r.bits(4).let { if (it == 0) "always" else "${-28 + 4 * (it - 1)} dB" })
                leaf("fddReportingQuantity", if (r.flag()) "Ec/No" else "RSCP")
                leaf("fddMultiratReporting", r.bits(2))
                leaf("fddQmin", "${FDD_QMIN[r.bits(3)]} dB")
            }
            if (r.flag()) {
                leaf("tddQoffset", r.bits(4))
                leaf("tddMultiratReporting", r.bits(2))
            }
        }
        if (r.flag()) f.group("gprsMeasurementParameters3g") {
            leaf("qsearchP", qsearch(r.bits(4)))
            leaf("searchPrio3g", if (r.flag()) "3G cells may be searched when BSIC decoding is required" else "not when BSIC decoding is required")
            if (r.flag()) {
                leaf("fddReportingQuantity", if (r.flag()) "Ec/No" else "RSCP")
                leaf("fddMultiratReporting", r.bits(2))
            }
            if (r.flag()) {
                leaf("fddReportingOffset", r.bits(3))
                leaf("fddReportingThreshold", r.bits(3))
            }
            if (r.flag()) leaf("tddMultiratReporting", r.bits(2))
            if (r.flag()) {
                leaf("tddReportingOffset", r.bits(3))
                leaf("tddReportingThreshold", r.bits(3))
            }
        }
        // Release additions, each behind an L/H bit (padding reads as L).
        if (!r.lh()) return
        if (r.flag()) f.group("additionalMeasurementParameters3g") {
            leaf("fddQminOffset", "${r.bits(3) * 2} dB")
            leaf("fddRscpMin", "${-114 + 2 * r.bits(4)} dBm")
        }
        if (r.flag() && r.flag()) f.leaf("fddReportingThreshold2", r.bits(6))
        if (!r.lh()) return
        f.leaf("ccnActive3g", if (r.flag()) "enabled" else "disabled")
        if (!r.lh()) return
        if (r.flag()) {
            f.leaf("reportingOffset700", r.bits(3))
            f.leaf("reportingThreshold700", r.bits(3))
        }
        if (r.flag()) {
            f.leaf("reportingOffset810", r.bits(3))
            f.leaf("reportingThreshold810", r.bits(3))
        }
        if (!r.lh()) return
        if (r.flag()) f.group("priorityAndEutranParameters") { priorities(this, r) }
        if (r.flag()) f.group("csg3g") {
            while (r.flag()) {
                pcidGroup(this, r, "psc", 9)
                val indices = ArrayList<Int>()
                while (r.flag()) indices += r.bits(5)
                if (indices.isNotEmpty()) leaf("utranFrequencyIndices", indices.joinToString(", "))
            }
            val uarfcns = ArrayList<String>()
            while (r.flag()) uarfcns += if (r.flag()) "TDD ${r.bits(14)}" else "FDD ${r.bits(14)}"
            if (uarfcns.isNotEmpty()) leaf("csgUarfcns", uarfcns.joinToString(", "))
        }
        if (r.flag()) f.group("csgEutran") {
            while (r.flag()) pcidGroup(this, r, "pcid", 9)
            val earfcns = ArrayList<Int>()
            while (r.flag()) earfcns += r.bits(16)
            if (earfcns.isNotEmpty()) leaf("csgEarfcns", earfcns.joinToString(", "))
        }
    }

    /**
     * Priority and E-UTRAN Parameters Description (§9.1.54): serving, 3G and LTE priorities, LTE neighbour frequencies.
     */
    private fun priorities(f: GsmFields, r: GsmBits) {
        if (r.flag()) f.group("servingCellPriority") {
            leaf("geranPriority", r.bits(3))
            leaf("threshPrioritySearch", threshold(r.bits(4)))
            leaf("threshGsmLow", threshold(r.bits(4)))
            leaf("hPrio", listOf("disabled", "5 dB", "4 dB", "3 dB")[r.bits(2)])
            leaf("tReselection", "${5 * (r.bits(2) + 1)} s")
        }
        if (r.flag()) f.group("priority3g") {
            leaf("utranStart", r.bits(1))
            leaf("utranStop", r.bits(1))
            if (r.flag()) {
                leaf("defaultUtranPriority", r.bits(3))
                leaf("defaultThreshUtran", "${2 * r.bits(5)} dB")
                leaf("defaultUtranQrxlevmin", "${-119 + 2 * r.bits(5)} dBm")
            }
            var index = 0
            while (r.flag()) {
                val frequencies = ArrayList<Int>()
                while (r.flag()) frequencies += r.bits(5)
                group("[${index++}]") {
                    if (frequencies.isNotEmpty()) leaf("utranFrequencyIndices", frequencies.joinToString(", "))
                    if (r.flag()) leaf("utranPriority", r.bits(3))
                    leaf("threshUtranHigh", "${2 * r.bits(5)} dB")
                    if (r.flag()) leaf("threshUtranLow", "${2 * r.bits(5)} dB")
                    if (r.flag()) leaf("utranQrxlevmin", "${-119 + 2 * r.bits(5)} dBm")
                }
            }
        }
        if (r.flag()) f.group("eutranParameters") {
            leaf("eutranCcnActive", if (r.flag()) "enabled" else "disabled")
            leaf("eutranStart", r.bits(1))
            leaf("eutranStop", r.bits(1))
            if (r.flag()) group("eutranMeasurementParameters") {
                leaf("qsearchCEutranInitial", qsearch(r.bits(4)))
                val rsrq = r.flag()
                leaf("eutranReportingQuantity", if (rsrq) "RSRQ" else "RSRP")
                leaf("eutranMultiratReporting", r.bits(2))
                if (!r.flag()) {
                    reportingThresholds(this, r, "Fdd", offsetFirst = false)
                    reportingThresholds(this, r, "Tdd", offsetFirst = false)
                } else {
                    reportingThresholds(this, r, "Fdd", offsetFirst = true)
                    reportingThresholds(this, r, "Tdd", offsetFirst = true)
                    leaf("reportingGranularity", r.bits(1))
                }
            }
            if (r.flag()) group("gprsEutranMeasurementParameters") {
                leaf("qsearchPEutran", qsearch(r.bits(4)))
                leaf("eutranReportingQuantity", if (r.flag()) "RSRQ" else "RSRP")
                leaf("eutranMultiratReporting", r.bits(2))
                reportingThresholds(this, r, "Fdd", offsetFirst = false)
                reportingThresholds(this, r, "Tdd", offsetFirst = false)
            }
            var index = 0
            while (r.flag()) {
                val earfcns = ArrayList<String>()
                while (r.flag()) {
                    val earfcn = r.bits(16)
                    earfcns += if (r.flag()) "$earfcn (${EUTRAN_BANDWIDTH.getOrElse(r.bits(3)) { "?" }} RB)" else earfcn.toString()
                }
                group("[${index++}]") {
                    leaf("earfcns", earfcns.joinToString(", ").ifEmpty { "none" })
                    if (r.flag()) leaf("eutranPriority", r.bits(3))
                    leaf("threshEutranHigh", "${2 * r.bits(5)} dB")
                    if (r.flag()) leaf("threshEutranLow", "${2 * r.bits(5)} dB")
                    if (r.flag()) leaf("eutranQrxlevmin", "${-140 + 2 * r.bits(5)} dBm")
                }
            }
            index = 0
            while (r.flag()) group("notAllowedCells[${index++}]") {
                pcidGroup(this, r, "pcid", 9)
                val frequencies = ArrayList<Int>()
                while (r.flag()) frequencies += r.bits(3)
                if (frequencies.isNotEmpty()) leaf("eutranFrequencyIndices", frequencies.joinToString(", "))
            }
            index = 0
            while (r.flag()) group("pcidToTaMapping[${index++}]") {
                while (r.flag()) pcidGroup(this, r, "pcid", 9)
                val frequencies = ArrayList<Int>()
                while (r.flag()) frequencies += r.bits(3)
                if (frequencies.isNotEmpty()) leaf("eutranFrequencyIndices", frequencies.joinToString(", "))
            }
        }
    }

    /** E-UTRAN reporting threshold, threshold 2 and offset of one duplex mode, each optional (§9.1.54). */
    private fun reportingThresholds(f: GsmFields, r: GsmBits, mode: String, offsetFirst: Boolean) {
        if (!r.flag()) return
        f.leaf(if (offsetFirst) "eutran${mode}MeasurementReportOffset" else "eutran${mode}ReportingThreshold", r.bits(if (offsetFirst) 6 else 3))
        if (r.flag()) f.leaf("eutran${mode}ReportingThreshold2", r.bits(6))
        if (r.flag()) f.leaf("eutran${mode}ReportingOffset", r.bits(3))
    }

    /**
     * A PCID group (§10.5.2.33b; a 3G CSG description's PSCs have the same shape): single cells, a bitmap of ranges of
     * 84, and high-bit patterns.
     */
    private fun pcidGroup(f: GsmFields, r: GsmBits, name: String, width: Int) {
        val cells = ArrayList<Int>()
        while (r.flag()) cells += r.bits(width)
        if (cells.isNotEmpty()) f.leaf("${name}s", cells.joinToString(", "))
        if (name == "pcid" && r.flag()) {
            val bitmap = r.bits(6)
            f.leaf("pcidBitmapGroup", (0 until 6).filter { bitmap and (1 shl it) != 0 }.joinToString(", ") { "${it * 84}–${it * 84 + 83}" })
        }
        val patterns = ArrayList<String>()
        while (r.flag()) {
            val length = r.bits(3) + 1
            val pattern = r.bits(length)
            val low = pattern shl (width - length)
            val sense = if (r.flag()) "excluded" else "included"
            patterns += "$low–${low or ((1 shl (width - length)) - 1)} $sense"
        }
        if (patterns.isNotEmpty()) f.leaf("${name}Patterns", patterns.joinToString(", "))
    }

    /**
     * FDD cell information (§9.1.54.1): NR_OF_FDD_CELLS W values coded as a range 1024 list (Annex J), each a
     * scrambling code (low nine bits) plus the diversity bit; FDD_Indic0 adds code 0.
     */
    private fun scramblingCodes(r: GsmBits, count: Int, zero: Boolean): List<String> {
        val total = FDD_CELL_BITS.getOrElse(count) { 0 }
        val w = ArrayList<Int>()
        var used = 0
        var index = 1
        while (used < total) {
            val width = 10 - (31 - Integer.numberOfLeadingZeros(index))
            if (width <= 0 || used + width > total) break
            w += r.bits(width)
            used += width
            index++
        }
        if (used < total) r.skip(total - used)
        val codes = ranged(w, 1024).map { value -> (value and 0x1FF).toString() + if (value and 0x200 != 0) " (diversity)" else "" }
        return (if (zero) listOf("0") else emptyList()) + codes
    }

    /** RTDs of one width (§9.1.54): an optional start index, then neighbour values per frequency. */
    private fun realTimeDifferences(r: GsmBits, width: Int): String {
        if (r.flag()) r.skip(5)
        val values = ArrayList<Int>()
        do {
            while (!r.flag()) values += r.bits(width)
        } while (!r.flag())
        return values.joinToString(", ").ifEmpty { "none" }
    }

    /** Qsearch (§10.5.2.33b): serving level threshold for searching other RATs. */
    private fun qsearch(value: Int): String = when (value) {
        in 0..6 -> "below ${-98 + 4 * value} dBm"
        7 -> "always"
        in 8..14 -> "above ${-78 + 4 * (value - 8)} dBm"
        else -> "never"
    }

    /** THRESH_Priority_Search and THRESH_GSM_low: from −98 dBm in 4 dB steps; 15 means always. */
    private fun threshold(value: Int): String = if (value == 15) "always" else "${-98 + 4 * value} dBm"

    private val FDD_QMIN = intArrayOf(-20, -6, -18, -8, -16, -10, -14, -12)
    private val FDD_CELL_BITS = intArrayOf(0, 10, 19, 28, 36, 44, 52, 60, 67, 74, 81, 88, 95, 102, 109, 116, 122)
    private val TDD_CELL_BITS = intArrayOf(0, 9, 17, 25, 32, 39, 46, 53, 59, 65, 71, 77, 83, 89, 95, 101, 106, 111, 116, 121, 126)
    private val EUTRAN_BANDWIDTH = listOf("6", "15", "25", "50", "75", "100")

    private val T3192_MS = intArrayOf(500, 1000, 1500, 0, 80, 120, 160, 200)
    private val DRX_TIMER_S = intArrayOf(0, 1, 2, 4, 8, 16, 32, 64)

    /** GPRS Cell Options (TS 44.060 §12.24), including the EGPRS extension. */
    fun gprsCellOptions(f: GsmFields, r: GsmBits) {
        f.group("gprsCellOptions") {
            leaf("nmo", listOf("I", "II", "III", "reserved")[r.bits(2)])
            leaf("t3168", "${(r.bits(3) + 1) * 500} ms")
            leaf("t3192", "${T3192_MS[r.bits(3)]} ms")
            leaf("drxTimerMax", "${DRX_TIMER_S[r.bits(3)]} s")
            leaf("accessBurstType", if (r.flag()) "11 bit" else "8 bit")
            leaf("controlAckType", if (r.flag()) "RLC/MAC control block" else "four access bursts")
            leaf("bsCvMax", r.bits(4))
            if (r.flag()) {
                leaf("panDec", r.bits(3))
                leaf("panInc", r.bits(3))
                leaf("panMax", (r.bits(3) + 1) * 4)
            }
            if (r.flag()) {
                val end = r.at + 6 + r.head(6) + 1
                group("extension") {
                    if (r.flag()) {
                        leaf("egprs", "supported")
                        leaf("egprsPacketChannelRequest", if (r.flag()) "two phase access by a plain request" else "EGPRS packet channel request")
                        leaf("bepPeriod", r.bits(4))
                    } else {
                        leaf("egprs", "not supported")
                    }
                    leaf("pfcFeatureMode", r.bits(1))
                    leaf("dtmSupport", r.bits(1))
                    leaf("bssPagingCoordination", r.bits(1))
                    if (r.at < end) leaf("ccnActive", r.bits(1))
                    if (r.at < end) leaf("nwExtUtbf", r.bits(1))
                    if (r.at < end) leaf("multipleTbfCapability", r.bits(1))
                    if (r.at < end) leaf("extUtbfNodata", r.bits(1))
                    if (r.at < end) leaf("dtmEnhancementsCapability", r.bits(1))
                }
                if (r.at < end) r.skip(end - r.at)
            }
        }
    }

    /** GPRS Power Control Parameters (TS 44.060 §12.9a, as carried in SI 13). */
    fun gprsPowerControl(f: GsmFields, r: GsmBits) {
        f.group("gprsPowerControlParameters") {
            leaf("alpha", GsmWords.alpha(r.bits(4)))
            leaf("tAvgW", r.bits(5))
            leaf("tAvgT", r.bits(5))
            leaf("pcMeasChan", if (r.flag()) "PDCH" else "BCCH")
            leaf("nAvgI", r.bits(4))
        }
    }

    /** Common part of SI 13 rest octets and PSI 13 after their first bits: change marks, then cell GPRS parameters. */
    fun si13Body(f: GsmFields, r: GsmBits) {
        f.leaf("bcchChangeMark", r.bits(3))
        f.leaf("siChangeField", r.bits(4))
        if (r.flag()) {
            f.leaf("si13ChangeMark", r.bits(2))
            f.group("gprsMobileAllocation") {
                leaf("hsn", r.bits(6))
                val lists = ArrayList<Int>()
                while (r.flag()) lists += r.bits(4)
                if (lists.isNotEmpty()) leaf("rflNumbers", lists.joinToString(", "))
                if (!r.flag()) {
                    val length = r.head(6) + 1
                    leaf("maBitmap", r.hex(length))
                } else {
                    val indexes = ArrayList<Int>()
                    while (r.flag()) indexes += r.bits(6)
                    leaf("arfcnIndexes", indexes.joinToString(", "))
                }
            }
        }
        if (r.flag()) {
            f.leaf("psi1RepeatPeriod", r.bits(4) + 1)
            f.leaf("pbcchDescription", "present")
            return
        }
        f.leaf("rac", r.bits(8))
        f.leaf("spgcCcchSup", r.bits(1))
        f.leaf("priorityAccessThr", r.bits(3))
        f.leaf("networkControlOrder", "NC${r.bits(2)}")
        gprsCellOptions(f, r)
        gprsPowerControl(f, r)
    }

    private fun si13(f: GsmFields, r: GsmBits) {
        if (!r.lh()) return
        si13Body(f, r)
        if (r.lh()) {
            f.leaf("sgsnRelease", if (r.flag()) "R99 or later" else "R98 or older")
            if (r.lh()) f.leaf("siStatusInd", r.bits(1))
        }
    }

    // ── Assignments ───────────────────────────────────────────────────────

    private fun immediateAssignment(f: GsmFields, o: Octets) {
        val head = o.u8()
        f.leaf("pageMode", PAGE_MODES[head and 3])
        val packet = head and 0x10 != 0
        f.leaf("assigns", when {
            !packet -> "a dedicated channel"
            head and 0x20 != 0 -> "a downlink TBF"
            else -> "a TBF"
        })
        if (head and 0x40 != 0) f.leaf("twoMessageAssignment", "the first of two")
        if (packet) packetChannelDescription(f, o.part(3)) else channelDescription(f, "channelDescription", o.take(3))
        requestReference(f, o.take(3))
        f.leaf("timingAdvance", o.u8() and 0x3F)
        f.leaf("mobileAllocation", GsmWords.hex(o.lv()).ifEmpty { "none" })
        if (o.left > 2 && u8(o.b, o.at) == 0x7C) {
            o.head()
            startingTime(f, "startingTime", o.take(2))
        }
        val r = o.bits()
        f.group("iaRestOctets") { iaRest(this, r) }
    }

    private fun startingTime(f: GsmFields, name: String, b: ByteArray) {
        val t1 = u8(b, 0) shr 3
        val t3 = ((u8(b, 0) and 7) shl 3) or (u8(b, 1) shr 5)
        val t2 = u8(b, 1) and 0x1F
        f.leaf(name, "frame ${51 * Math.floorMod(t3 - t2, 26) + t3 + 51 * 26 * t1} (modulo 42432)")
    }

    /** A TBF's dynamic or fixed allocation in an Immediate Assignment: TFI, polling, USF or bitmap. */
    private fun iaAllocation(f: GsmFields, r: GsmBits) {
        f.leaf("tfiAssignment", r.bits(5))
        f.leaf("polling", r.bits(1))
        if (!r.flag()) {
            f.leaf("allocation", "dynamic")
            f.leaf("usf", r.bits(3))
            f.leaf("usfGranularity", if (r.flag()) "four blocks" else "one block")
            if (r.flag()) {
                f.leaf("p0", "${r.bits(4) * 2} dB")
                f.leaf("prMode", r.bits(1))
            }
        } else {
            f.leaf("allocation", "fixed")
            val length = r.head(5)
            f.leaf("allocationBitmap", r.hex(length))
            if (r.flag()) {
                f.leaf("p0", "${r.bits(4) * 2} dB")
                r.skip(1)
                f.leaf("prMode", r.bits(1))
            }
        }
    }

    private fun powerAndStart(f: GsmFields, r: GsmBits) {
        if (r.flag()) f.leaf("alpha", GsmWords.alpha(r.bits(4)))
        f.leaf("gamma", GsmWords.gamma(r.bits(5)))
        if (r.flag()) f.leaf("timingAdvanceIndex", r.bits(4))
        if (r.flag()) f.leaf("tbfStartingTime", "0x%04x".format(r.bits(16)))
    }

    /** IA Rest Octets (§10.5.2.16): TBF parameters of a packet assignment on CCCH. */
    private fun iaRest(f: GsmFields, r: GsmBits) {
        val first = r.lh()
        val second = r.lh()
        when {
            !first && second -> when {
                !r.flag() && !r.flag() -> f.group("egprsPacketUplinkAssignment") {
                    leaf("extendedRa", r.bits(5))
                    if (r.flag()) {
                        val asked = ArrayList<Int>()
                        do asked += r.bits(4) while (r.flag())
                        leaf("accessTechnologiesRequest", asked.joinToString(", "))
                    }
                    if (r.flag()) {
                        iaAllocation(this, r)
                        leaf("egprsChannelCodingCommand", GsmWords.mcs(r.bits(4)))
                        leaf("tlliBlockChannelCoding", if (r.flag()) "as commanded" else "MCS-1")
                        if (r.flag()) leaf("bepPeriod2", r.bits(4))
                        leaf("resegment", r.bits(1))
                        leaf("egprsWindowSize", GsmWords.window(r.bits(5)))
                        powerAndStart(this, r)
                    } else {
                        leaf("allocation", "multi block")
                        if (r.flag()) leaf("alpha", GsmWords.alpha(r.bits(4)))
                        leaf("gamma", GsmWords.gamma(r.bits(5)))
                        leaf("tbfStartingTime", "0x%04x".format(r.bits(16)))
                        leaf("radioBlocksAllocated", r.bits(2) + 1)
                    }
                }
                else -> f.leaf("assignment", "multiple blocks packet downlink assignment")
            }
            first && second -> when (r.head(2)) {
                0 -> f.group("packetUplinkAssignment") {
                    if (r.flag()) {
                        iaAllocation(this, r)
                        leaf("channelCodingCommand", GsmWords.cs(r.bits(2)))
                        leaf("tlliBlockChannelCoding", if (r.flag()) "as commanded" else "CS-1")
                        powerAndStart(this, r)
                    } else {
                        leaf("allocation", "single block")
                        if (r.flag()) leaf("alpha", GsmWords.alpha(r.bits(4)))
                        leaf("gamma", GsmWords.gamma(r.bits(5)))
                        r.skip(2)
                        leaf("tbfStartingTime", "0x%04x".format(r.bits(16)))
                    }
                }
                1 -> f.group("packetDownlinkAssignment") {
                    leaf("tlli", "%08x".format(r.long(32)))
                    if (r.flag()) {
                        leaf("tfiAssignment", r.bits(5))
                        leaf("rlcMode", if (r.flag()) "unacknowledged" else "acknowledged")
                        if (r.flag()) leaf("alpha", GsmWords.alpha(r.bits(4)))
                        leaf("gamma", GsmWords.gamma(r.bits(5)))
                        leaf("polling", r.bits(1))
                        leaf("taValid", r.bits(1))
                    }
                    if (r.flag()) leaf("timingAdvanceIndex", r.bits(4))
                    if (r.flag()) leaf("tbfStartingTime", "0x%04x".format(r.bits(16)))
                    if (r.flag()) {
                        leaf("p0", "${r.bits(4) * 2} dB")
                        r.skip(1)
                        leaf("prMode", r.bits(1))
                    }
                    if (r.lh()) {
                        leaf("egprsWindowSize", GsmWords.window(r.bits(5)))
                        leaf("linkQualityMeasurementMode", r.bits(2))
                        if (r.flag()) leaf("bepPeriod2", r.bits(4))
                    }
                }
                else -> f.leaf("assignment", "second part packet assignment")
            }
            first -> f.leaf("frequencyParametersBeforeTime", "present")
        }
    }

    // ── Dedicated channel ─────────────────────────────────────────────────

    /** Measurement results of a SACCH report (§10.5.2.20). */
    private fun measurementResults(f: GsmFields, r: GsmBits) {
        f.group("measurementResults") {
            leaf("baUsed", r.bits(1))
            leaf("dtxUsed", r.bits(1))
            leaf("rxlevFullServingCell", "${-110 + r.bits(6)} dBm")
            leaf("baUsed3g", r.bits(1))
            leaf("measValid", if (r.flag()) "not valid" else "valid")
            leaf("rxlevSubServingCell", "${-110 + r.bits(6)} dBm")
            r.skip(1)
            leaf("rxqualFullServingCell", r.bits(3))
            leaf("rxqualSubServingCell", r.bits(3))
            val count = r.bits(3)
            leaf("neighbours", if (count == 7) "no neighbour information" else count.toString())
            if (count == 7) return@group
            for (index in 1..count) {
                group("neighbour$index") {
                    leaf("rxlev", "${-110 + r.bits(6)} dBm")
                    leaf("bcchFreqIndex", r.bits(5))
                    val bsic = r.bits(6)
                    leaf("bsic", "${bsic shr 3}${bsic and 7}")
                }
            }
        }
    }

    /** Fixed-length optional IEs by IEI: name and value length. */
    private val FIXED = mapOf(
        0x7C to ("startingTime" to 2), 0x62 to ("cellChannelDescription" to 16), 0x63 to ("channelMode" to 1),
        0x64 to ("descriptionOfSecondChannel" to 3), 0x66 to ("channelModeOfSecondChannel" to 1),
        0x1C to ("descriptionOfFirstChannelBeforeTime" to 3), 0x1D to ("descriptionOfSecondChannelBeforeTime" to 3),
        0x1E to ("frequencyChannelSequenceBeforeTime" to 9), 0x69 to ("frequencyChannelSequence" to 9),
        0x12 to ("frequencyShortList" to 9), 0x02 to ("frequencyShortList" to 9),
    )

    /** IEs with a length octet. */
    private val LENGTHED = mapOf(
        0x05 to "frequencyList", 0x72 to "mobileAllocation", 0x10 to "multislotAllocation", 0x03 to "multiRateConfiguration",
        0x19 to "frequencyListBeforeTime", 0x21 to "mobileAllocationBeforeTime", 0x73 to "baRange", 0x74 to "groupChannelDescription",
        0x75 to "baListPref", 0x76 to "utranFrequencyList", 0x77 to "cellSelectionIndicator", 0x13 to "individualPriorities",
        0x7D to "timeDifference", 0x17 to "mobileIdentity", 0x20 to "mobileStationClassmark3", 0x7B to "vgcsTargetModeIndication",
        0x65 to "cellChannelDescription",
    )

    /** IEs whose value is the low nibble of the IEI octet. */
    private val HALVES = mapOf(0x9 to "cipherModeSetting", 0xC to "gprsResumption", 0xD to "synchronizationIndication", 0x8 to "groupCipherKeyNumber")

    /**
     * Optional IEs after the mandatory part (§10.5): a half-octet value in the IEI octet when its top bit is set, a
     * fixed-length value, or a length and value.
     */
    private fun options(f: GsmFields, o: Octets) {
        while (o.left > 0) {
            val identifier = o.head()
            if (identifier == 0x2B && o.b.drop(o.at).all { it.toInt() and 0xFF == 0x2B }) return   // the filler
            if (identifier and 0x80 != 0) {
                val name = HALVES[identifier shr 4] ?: "element 0x%x-".format(identifier shr 4)
                if (identifier shr 4 == 0x9) cipherMode(f, identifier and 0x0F) else f.leaf(name, identifier and 0x0F)
                continue
            }
            val fixed = FIXED[identifier]
            if (fixed != null) {
                val value = o.take(fixed.second)
                when (identifier) {
                    0x7C -> startingTime(f, fixed.first, value)
                    0x62 -> frequencyList(f, fixed.first, value, neighbours = false)
                    0x63, 0x66 -> f.leaf(fixed.first, channelMode(u8(value, 0)))
                    0x64, 0x1C, 0x1D -> channelDescription(f, fixed.first, value)
                    else -> f.leaf(fixed.first, GsmWords.hex(value))
                }
                continue
            }
            val value = o.lv()
            val name = LENGTHED[identifier] ?: "element 0x%02x".format(identifier)
            when (identifier) {
                0x05, 0x19 -> frequencyList(f, name, value, neighbours = false)
                0x17 -> f.add(GsmWords.mobileIdentity(name, value))
                0x20 -> f.add(NasCapabilities.classmark3(name, value))
                else -> f.leaf(name, GsmWords.hex(value))
            }
        }
    }

    /** An EGPRS packet channel request: what it asks for, with the phone's multislot class in a one phase access. */
    private fun packetChannelRequest(f: GsmFields, request: Int) {
        f.leaf("messageType", L3.PACKET_CHANNEL_REQUEST)
        f.leaf("randomAccess", "0x%03x".format(request))
        f.leaf("establishmentCause", GsmRr.packetCause(request))
        if (request shr 10 == 0) f.leaf("multislotClass", request shr 5)
    }

    /** A channel request octet: establishment cause (depends on the cell's NECI) and random bits. */
    private fun channelRequest(f: GsmFields, ra: Int) {
        f.leaf("messageType", L3.CHANNEL_REQUEST)
        f.leaf("randomAccess", "0x%02x".format(ra))
        val new = GsmRr.establishmentCause(ra, neci = true)
        val old = GsmRr.establishmentCause(ra, neci = false)
        if (new == old) f.leaf("establishmentCause", new) else {
            f.leaf("establishmentCause", "$new (NECI 1)")
            f.leaf("establishmentCauseWithoutNeci", old)
        }
    }
}
