package com.efira.app.modem.asn1

/**
 * Bit-level decoder for 1xEV-DO (3GPP2 C.S0024 / C.R1001) Signaling Network Protocol (SNP) messages across
 * subprotocols 0x00..0x18, including generic InConfigurationProtocol (0x50..0x54) negotiation and GAUP messages.
 */
internal object EvdoTree {
    const val ICD_HEADER_SIZE = 11

    val PROTOCOLS: Map<Int, String> = mapOf(
        0x00 to "Physical Layer",
        0x01 to "Control Channel MAC",
        0x02 to "Access Channel MAC",
        0x03 to "Forward Traffic Channel MAC",
        0x04 to "Reverse Traffic Channel MAC",
        0x05 to "Key Exchange",
        0x06 to "Authentication",
        0x07 to "Encryption",
        0x08 to "Security",
        0x09 to "Packet Consolidation",
        0x0A to "Air-Link Management",
        0x0B to "Initialization State",
        0x0C to "Idle State",
        0x0D to "Connected State",
        0x0E to "Route Update",
        0x0F to "Overhead Messages",
        0x10 to "Session Management",
        0x11 to "Address Management",
        0x12 to "Session Configuration",
        0x13 to "Stream",
        0x14 to "Stream 1 Packet Application",
        0x15 to "Stream 2 Packet Application",
        0x16 to "Stream 3 Packet Application",
        0x17 to "Broadcast Security",
        0x18 to "Default Broadcast",
    )

    private val CONFIG_MESSAGES: Map<Int, String> = mapOf(
        0x50 to "ConfigurationRequest",
        0x51 to "ConfigurationResponse",
        0x52 to "AttributeUpdateRequest",
        0x53 to "AttributeUpdateAccept",
        0x54 to "AttributeUpdateReject",
    )

    private val PACKET_APP_MESSAGES: Map<Int, String> = mapOf(
        0x00 to "RLPReset", 0x01 to "RLPResetAck", 0x02 to "RLPNak", 0x03 to "FlowControl",
        0x04 to "ReservationOnRequest", 0x05 to "ReservationOffRequest", 0x06 to "ReservationAccept",
        0x07 to "ReservationReject", 0x08 to "ReservationKKIdleRequest", 0x09 to "DataOverSignaling",
        0x0A to "DataOverSignalingAck",
    )

    private val MESSAGES: Map<Int, Map<Int, String>> = mapOf(
        0x00 to mapOf(0x00 to "PhysicalLayerConfig"),
        0x01 to mapOf(0x00 to "ControlChannelMACConfig", 0x01 to "ControlChannelMACStatus"),
        0x02 to mapOf(0x00 to "AccessParameters"),
        0x03 to mapOf(
            0x00 to "FixedModeEnable", 0x01 to "FixedModeXoff", 0x02 to "FixedModeEnableAck",
            0x03 to "FixedModeXoffAck", 0x04 to "DRCGating", 0x05 to "MultiUserPacket",
        ),
        0x04 to mapOf(
            0x00 to "BroadcastReverseRateLimit", 0x01 to "UnicastReverseRateLimit",
            0x02 to "ReverseRateLimitAck", 0x03 to "T2PInflow",
        ),
        0x05 to mapOf(
            0x00 to "KeyRequest", 0x01 to "KeyResponse", 0x02 to "ANKeyComplete", 0x03 to "ATKeyComplete",
        ),
        0x06 to mapOf(0x00 to "Challenge", 0x01 to "ChallengeResponse"),
        0x07 to mapOf(0x00 to "EncryptionConfig", 0x01 to "EncryptionAck"),
        0x08 to mapOf(0x00 to "SecurityConfig", 0x01 to "SecurityAck"),
        0x09 to mapOf(0x00 to "PacketConsolidationConfig", 0x01 to "PacketConsolidationAck"),
        0x0A to mapOf(0x00 to "Reset", 0x01 to "ResetAck", 0x02 to "Redirect"),
        0x0B to mapOf(0x00 to "Sync"),
        0x0C to mapOf(0x00 to "Page", 0x01 to "ConnectionRequest", 0x02 to "ConnectionDeny", 0x03 to "SlottedMode"),
        0x0D to mapOf(0x00 to "ConnectionClose", 0x01 to "OpenConnectionRequest"),
        0x0E to mapOf(
            0x00 to "RouteUpdate", 0x01 to "TrafficChannelAssignment", 0x02 to "TrafficChannelComplete",
            0x03 to "RouteUpdateRequest", 0x04 to "AttributeUpdateRequest",
        ),
        0x0F to mapOf(0x00 to "QuickConfig", 0x01 to "SectorParameters"),
        0x10 to mapOf(0x00 to "SessionClose", 0x01 to "KeepAliveRequest", 0x02 to "KeepAliveResponse"),
        0x11 to mapOf(
            0x00 to "UATIRequest", 0x01 to "UATIAssignment", 0x02 to "UATIComplete",
            0x03 to "HardwareIDRequest", 0x04 to "HardwareIDResponse",
        ),
        0x12 to mapOf(0x00 to "ConfigurationStart", 0x01 to "ConfigurationComplete"),
        0x13 to mapOf(0x00 to "StreamConfigRequest", 0x01 to "StreamConfigResponse"),
        0x14 to PACKET_APP_MESSAGES,
        0x15 to PACKET_APP_MESSAGES,
        0x16 to PACKET_APP_MESSAGES,
        0x17 to mapOf(0x00 to "BroadcastKeyRequest", 0x01 to "BroadcastKeyResponse"),
        0x18 to mapOf(0x00 to "BroadcastOverhead", 0x01 to "BroadcastRegistration"),
    )

    /** Returns true if [p] starts with the 11-byte HDR signaling log header followed by a valid SNP header. */
    fun hasIcdHeader(p: ByteArray): Boolean {
        if (p.size < ICD_HEADER_SIZE + 2) return false
        val band = p[0].toInt() and 0xFF
        val pilotPn = (p[3].toInt() and 0xFF) or ((p[4].toInt() and 0xFF) shl 8)
        val syncCc = p[10].toInt() and 0xFF
        val protoId = p[ICD_HEADER_SIZE].toInt() and 0x7F
        return band <= 21 && pilotPn <= 511 && syncCc <= 1 && protoId in PROTOCOLS
    }

    /** Returns (messageName, protocolName) for an EV-DO SNP PDU. */
    fun describe(pdu: ByteArray): Pair<String, String?> {
        if (pdu.isEmpty()) return "1xEV Signaling" to null
        val header = pdu[0].toInt() and 0xFF
        val inConfig = (header and 0x80) != 0
        val protoId = header and 0x7F
        val protoName = PROTOCOLS[protoId] ?: "Protocol 0x%02X".format(protoId)
        val msgId = if (pdu.size >= 2) pdu[1].toInt() and 0xFF else return protoName to null
        val msgName = if (inConfig) {
            CONFIG_MESSAGES[msgId] ?: MESSAGES[protoId]?.get(msgId) ?: "Config Message 0x%02X".format(msgId)
        } else {
            MESSAGES[protoId]?.get(msgId) ?: "1xEV Message 0x%02X".format(msgId)
        }
        return msgName to protoName
    }

    fun decode(pdu: ByteArray, channel: String?, uplink: Boolean?): AsnNode? {
        if (pdu.isEmpty()) return null
        val header = pdu[0].toInt() and 0xFF
        val inConfig = (header and 0x80) != 0
        val protoId = header and 0x7F
        val protoName = PROTOCOLS[protoId] ?: "Protocol 0x%02X".format(protoId)
        val msgId = if (pdu.size >= 2) pdu[1].toInt() and 0xFF else {
            return AsnNode(protoName, null, listOf(leaf("protocol", "0x%02X ($protoName)".format(protoId))))
        }
        val (msgName, _) = describe(pdu)
        val out = ArrayList<AsnNode>()
        channel?.let { out += leaf("channel", it) }
        uplink?.let { out += leaf("direction", if (it) "Uplink" else "Downlink") }
        out += leaf("inConfigurationProtocol", if (inConfig) "true" else "false")
        out += leaf("protocolId", "0x%02X ($protoName)".format(protoId))
        out += leaf("messageId", "0x%02X ($msgName)".format(msgId))

        val r = Bits(pdu, 16)
        if (inConfig && msgId in CONFIG_MESSAGES) {
            configMessage(msgId, r, out)
        } else when (protoId) {
            0x02 -> if (msgId == 0x00) accessParameters(r, out)
            0x03 -> ftcMac(msgId, r, out)
            0x04 -> rtcMac(msgId, r, out)
            0x0A -> if (msgId == 0x02) redirect(r, out)
            0x0B -> if (msgId == 0x00) sync(r, out)
            0x0C -> idleState(msgId, r, out)
            0x0D -> if (msgId == 0x00) r.read(3)?.let { out += leaf("closeReason", "$it (${CLOSE_REASONS[it] ?: "unknown"})") }
            0x0E -> routeUpdate(msgId, r, out)
            0x0F -> overhead(msgId, r, out)
            0x10 -> sessionManagement(msgId, r, out)
            0x11 -> addressManagement(msgId, r, out)
            0x14, 0x15, 0x16 -> packetApp(msgId, r, out)
            0x18 -> if (msgId == 0x00) broadcastOverhead(r, out)
        }

        if (r.remaining > 0) {
            out += leaf("remainingBits", "${r.remaining}")
            val remBytes = r.remainingBytes()
            if (remBytes.isNotEmpty()) out += leaf("remainingData", AsnSchema.hex(remBytes))
        }
        return AsnNode(msgName, null, out)
    }

    // ── Generic InConfigurationProtocol (0x50..0x54) ─────────────────────────

    private fun configMessage(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        r.read(8)?.let { out += leaf("transactionId", it.toString()) }
        if (msgId == 0x54) {
            r.read(8)?.let { out += leaf("attributeId", "0x%02X".format(it)) }
            return
        }
        val attrs = ArrayList<AsnNode>()
        var idx = 0
        while (idx < 16 && r.remaining >= 16) {
            val length = r.read(8) ?: break
            if (length < 1 || r.remaining < length * 8) break
            val attrId = r.read(8) ?: break
            val valueLen = length - 1
            val value = r.readBytes(valueLen) ?: break
            attrs += AsnNode("[${idx++}]", null, listOf(
                leaf("length", "$length bytes"),
                leaf("attributeId", "0x%02X".format(attrId)),
                leaf("value", AsnSchema.hex(value)),
            ))
        }
        if (attrs.isNotEmpty()) out += AsnNode("attributes", null, attrs)
    }

    // ── Protocol 0x02: Access Channel MAC ────────────────────────────────────

    private fun accessParameters(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("accessCycleDuration", "${r.read(8) ?: return} slots")
        out += leaf("sectorAccessMaxRate", (r.read(4) ?: return).toString())
        out += leaf("openLoopAdjust", "${r.readSigned(8) ?: return} dB")
        out += leaf("probeInitialAdjust", "${r.readSigned(5) ?: return} dB")
        out += leaf("probeNumStep", (r.read(4) ?: return).toString())
        out += leaf("powerStep", "${r.read(4) ?: return} dB")
        out += leaf("preambleLength", "${r.read(3) ?: return} slots")
        out += leaf("capsuleLengthMax", (r.read(4) ?: return).toString())
        val persistence = ArrayList<AsnNode>()
        for (i in 0..3) {
            val v = r.read(6) ?: break
            persistence += leaf("aPersistence$i", v.toString())
        }
        if (persistence.isNotEmpty()) out += AsnNode("persistence", null, persistence)
    }

    // ── Protocol 0x03/0x04: FTC/RTC MAC ──────────────────────────────────────

    private fun ftcMac(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        if (msgId == 0x00 || msgId == 0x04) r.read(4)?.let { out += leaf("parameter", it.toString()) }
    }

    private fun rtcMac(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        if (msgId == 0x00 || msgId == 0x01) {
            r.read(4)?.let { out += leaf("reverseRateLimit", it.toString()) }
        }
    }

    // ── Protocol 0x0A: Air-Link Management ───────────────────────────────────

    private fun redirect(r: Bits, out: MutableList<AsnNode>) {
        val count = r.read(4) ?: return
        out += leaf("numChannels", count.toString())
        val channels = ArrayList<AsnNode>()
        for (i in 0 until count) {
            val sysType = r.read(8) ?: break
            val band = r.read(5) ?: break
            val ch = r.read(11) ?: break
            channels += AsnNode("[$i]", null, listOf(
                leaf("systemType", sysType.toString()),
                leaf("bandClass", band.toString()),
                leaf("channelNumber", ch.toString()),
            ))
        }
        if (channels.isNotEmpty()) out += AsnNode("channels", null, channels)
    }

    // ── Protocol 0x0B: Initialization State ──────────────────────────────────

    private fun sync(r: Bits, out: MutableList<AsnNode>) {
        out += leaf("maximumRevision", (r.read(8) ?: return).toString())
        out += leaf("minimumRevision", (r.read(8) ?: return).toString())
        out += leaf("pilotPn", (r.read(9) ?: return).toString())
        out += leaf("systemTime", (r.readLong(37) ?: return).toString())
    }

    // ── Protocol 0x0C: Idle State ────────────────────────────────────────────

    private fun idleState(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        when (msgId) {
            0x01 -> {
                out += leaf("transactionId", (r.read(8) ?: return).toString())
                val reason = r.read(4) ?: return
                out += leaf("requestReason", "$reason (${CONN_REQ_REASONS[reason] ?: "unknown"})")
            }
            0x02 -> {
                out += leaf("transactionId", (r.read(8) ?: return).toString())
                val reason = r.read(3) ?: return
                out += leaf("denyReason", "$reason (${CONN_DENY_REASONS[reason] ?: "unknown"})")
            }
        }
    }

    // ── Protocol 0x0E: Route Update ──────────────────────────────────────────

    private fun routeUpdate(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        when (msgId) {
            0x00 -> {
                out += leaf("referencePilotPn", (r.read(9) ?: return).toString())
                out += leaf("referencePilotStrength", "-${(r.read(6) ?: return) * 0.5} dB")
                out += leaf("referenceKeep", if ((r.read(1) ?: return) != 0) "true" else "false")
                val num = r.read(4) ?: return
                out += leaf("numPilots", num.toString())
                val pilots = ArrayList<AsnNode>()
                for (i in 0 until num) {
                    val phase = r.read(9) ?: break
                    val strength = r.read(6) ?: break
                    val keep = r.read(1) ?: break
                    pilots += AsnNode("[$i]", null, listOf(
                        leaf("pilotPnPhase", phase.toString()),
                        leaf("pilotStrength", "-${strength * 0.5} dB"),
                        leaf("keep", if (keep != 0) "true" else "false"),
                    ))
                }
                if (pilots.isNotEmpty()) out += AsnNode("pilots", null, pilots)
            }
            0x01 -> {
                out += leaf("messageSequence", (r.read(8) ?: return).toString())
                out += leaf("frameOffset", (r.read(4) ?: return).toString())
                out += leaf("drcLockPeriod", (r.read(1) ?: return).toString())
                out += leaf("drcLockLength", (r.read(2) ?: return).toString())
                val chIncl = r.read(1) ?: return
                out += leaf("channelIncluded", if (chIncl != 0) "true" else "false")
                if (chIncl == 1) {
                    r.read(5)?.let { out += leaf("bandClass", it.toString()) }
                    r.read(11)?.let { out += leaf("channelNumber", it.toString()) }
                }
                val num = r.read(4) ?: return
                out += leaf("numPilots", num.toString())
                val pilots = ArrayList<AsnNode>()
                for (i in 0 until num) {
                    val pn = r.read(9) ?: break
                    val drcCover = r.read(3) ?: break
                    val macIdx = r.read(6) ?: break
                    val rpcBit = r.read(1) ?: break
                    pilots += AsnNode("[$i]", null, listOf(
                        leaf("pilotPn", pn.toString()),
                        leaf("drcCover", drcCover.toString()),
                        leaf("macIndex", macIdx.toString()),
                        leaf("rpcBit", rpcBit.toString()),
                    ))
                }
                if (pilots.isNotEmpty()) out += AsnNode("pilots", null, pilots)
            }
            0x02 -> r.read(8)?.let { out += leaf("messageSequence", it.toString()) }
        }
    }

    // ── Protocol 0x0F: Overhead Messages ─────────────────────────────────────

    private fun overhead(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        when (msgId) {
            0x00 -> {
                out += leaf("colorCode", (r.read(8) ?: return).toString())
                out += leaf("sectorId24", "0x%06X".format(r.read(24) ?: return))
                out += leaf("sectorSignature", "0x%04X".format(r.read(16) ?: return))
                out += leaf("accessSignature", "0x%04X".format(r.read(16) ?: return))
                out += leaf("redirect", if ((r.read(1) ?: return) != 0) "true" else "false")
                r.read(6)?.let { out += leaf("rpcCount", it.toString()) }
                r.read(16)?.let { out += leaf("forwardTrafficValid", "0x%04X".format(it)) }
            }
            0x01 -> {
                out += leaf("countryCode", (r.read(12) ?: return).toString())
                val s0 = r.readLong(64) ?: return
                val s1 = r.readLong(64) ?: return
                out += leaf("sectorId", "%016X%016X".format(s0, s1))
                out += leaf("subnetMask", (r.read(8) ?: return).toString())
                out += leaf("sectorSignature", "0x%04X".format(r.read(16) ?: return))
                val lat = r.readSigned(22) ?: return
                val lon = r.readSigned(23) ?: return
                out += leaf("latitude", "%.5f deg".format(lat * 0.25 / 3600.0))
                out += leaf("longitude", "%.5f deg".format(lon * 0.25 / 3600.0))
                out += leaf("routeUpdateRadius", (r.read(11) ?: return).toString())
                out += leaf("leapSeconds", "${r.read(8) ?: return} s")
                val ltm = r.readSigned(6) ?: return
                val mins = ltm * 30
                val abs = if (mins >= 0) mins else -mins
                out += leaf("localTimeOffset", "%s%02d:%02d".format(if (mins >= 0) "+" else "-", abs / 60, abs % 60))
                r.read(2)?.let { out += leaf("reverseLinkSilenceDuration", it.toString()) }
                r.read(2)?.let { out += leaf("reverseLinkSilencePeriod", it.toString()) }
                val chCount = r.read(5) ?: return
                out += leaf("channelCount", chCount.toString())
                val channels = ArrayList<AsnNode>()
                for (i in 0 until chCount) {
                    val sysType = r.read(8) ?: break
                    val band = r.read(5) ?: break
                    val ch = r.read(11) ?: break
                    channels += AsnNode("[$i]", null, listOf(
                        leaf("systemType", sysType.toString()),
                        leaf("bandClass", band.toString()),
                        leaf("channelNumber", ch.toString()),
                    ))
                }
                if (channels.isNotEmpty()) out += AsnNode("channels", null, channels)
                val ngCount = r.read(5) ?: return
                out += leaf("neighborCount", ngCount.toString())
                val neighbors = ArrayList<AsnNode>()
                for (i in 0 until ngCount) {
                    val pn = r.read(9) ?: break
                    val win = r.read(4) ?: break
                    neighbors += AsnNode("[$i]", null, listOf(leaf("pilotPn", pn.toString()), leaf("searchWindowSize", win.toString())))
                }
                if (neighbors.isNotEmpty()) out += AsnNode("neighbors", null, neighbors)
            }
        }
    }

    // ── Protocol 0x10: Session Management ────────────────────────────────────

    private fun sessionManagement(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        when (msgId) {
            0x00 -> {
                val reason = r.read(3) ?: return
                out += leaf("closeReason", "$reason (${SESSION_CLOSE_REASONS[reason] ?: "unknown"})")
                val moreLen = r.read(8) ?: return
                out += leaf("moreInfoLen", moreLen.toString())
                if (moreLen > 0) r.readBytes(moreLen)?.let { out += leaf("moreInfo", AsnSchema.hex(it)) }
            }
            0x01, 0x02 -> r.read(8)?.let { out += leaf("transactionId", it.toString()) }
        }
    }

    // ── Protocol 0x11: Address Management ────────────────────────────────────

    private fun addressManagement(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        when (msgId) {
            0x00 -> r.read(8)?.let { out += leaf("transactionId", it.toString()) }
            0x01 -> {
                out += leaf("transactionId", (r.read(8) ?: return).toString())
                out += leaf("uatiSubnetMask", (r.read(7) ?: return).toString())
                val incl104 = r.read(1) ?: return
                out += leaf("uati104Included", if (incl104 != 0) "true" else "false")
                if (incl104 == 1) r.readBytes(13)?.let { out += leaf("uati104", AsnSchema.hex(it)) }
                r.readLong(24)?.let { out += leaf("uati24", "0x%06X".format(it)) }
                r.read(8)?.let { out += leaf("uatiColorCode", it.toString()) }
            }
            0x04 -> {
                val hwType = r.read(8) ?: return
                val hwLen = r.read(8) ?: return
                out += leaf("hardwareIdType", hwType.toString())
                out += leaf("hardwareIdLength", hwLen.toString())
                if (hwLen > 0) r.readBytes(hwLen)?.let { out += leaf("hardwareId", AsnSchema.hex(it)) }
            }
        }
    }

    // ── Protocol 0x14..0x16: Packet Application ──────────────────────────────

    private fun packetApp(msgId: Int, r: Bits, out: MutableList<AsnNode>) {
        when (msgId) {
            0x00, 0x01 -> r.read(8)?.let { out += leaf("flowId", it.toString()) }
            0x04, 0x05, 0x06, 0x07, 0x08 -> r.read(8)?.let { out += leaf("reservationLabel", it.toString()) }
            0x09 -> {
                r.read(8)?.let { out += leaf("flowId", it.toString()) }
                r.read(8)?.let { out += leaf("messageSequence", it.toString()) }
            }
            0x0A -> r.read(8)?.let { out += leaf("messageSequence", it.toString()) }
        }
    }

    // ── Protocol 0x18: Default Broadcast ─────────────────────────────────────

    private fun broadcastOverhead(r: Bits, out: MutableList<AsnNode>) {
        r.read(8)?.let { out += leaf("broadcastOverheadSignature", "0x%02X".format(it)) }
        r.read(4)?.let { out += leaf("flowDiscriminatorLength", it.toString()) }
        r.read(4)?.let { out += leaf("numFlows", it.toString()) }
    }

    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())

    private val CONN_REQ_REASONS = mapOf(0 to "AT initiated", 1 to "AN initiated")
    private val CONN_DENY_REASONS = mapOf(0 to "General", 1 to "Network busy", 2 to "Authentication/Billing failure")
    private val CLOSE_REASONS = mapOf(0 to "Normal close", 1 to "Connection error", 2 to "Reply timeout")
    private val SESSION_CLOSE_REASONS = mapOf(
        0 to "Normal close", 1 to "Close reply", 2 to "Protocol error", 3 to "Protocol config failure",
        4 to "Session config failure", 5 to "Session lost", 6 to "Session unreachable",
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
