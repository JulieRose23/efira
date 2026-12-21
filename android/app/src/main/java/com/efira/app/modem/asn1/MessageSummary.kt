package com.efira.app.modem.asn1

import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/**
 * Text appended to a message name: nested messages after "//", separated by ";" (NAS in RRC, NR configuration carried
 * by LTE, a session message in a mobility one), and a detail after " : " (RATs a capability enquiry asks for, SI
 * blocks, a cause). Examples: "UE Capability Enquiry : eutra,nr,eutra-nr", "RRC Connection Reconfiguration//Protected
 * EPS NAS msg;Radio Bearer Config (PDU)", "Attach Accept//Activate Default EPS Bearer Context Request : PDN type IPv6
 * only allowed".
 */
class MessageSummary(val inside: String?, val detail: String?) {
    companion object {
        /** Label for a ciphered NAS message. */
        const val PROTECTED_LTE = "Protected EPS NAS msg"
        const val PROTECTED_NR = "Protected NAS msg"

        /** Messages whose content adds to the summary; only these are decoded for it. */
        private val LTE_RRC = setOf(
            "System Information", "UE Capability Enquiry", "UE Capability Information", "RRC Connection Request", "RRC Connection Resume Request",
            "RRC Connection Reconfiguration", "DL Information Transfer", "UL Information Transfer", "RRC Connection Setup Complete",
        )
        private val NR_RRC = setOf(
            "System Information", "UE Capability Enquiry", "UE Capability Information", "RRC Setup Request", "RRC Resume Request",
            "RRC Resume Request 1", "RRC Reestablishment Request", "RRC Reconfiguration", "DL Information Transfer", "UL Information Transfer",
            "RRC Setup Complete", "RRC Resume Complete",
        )

        /**
         * A message's summary, or null if there is nothing to add; [decode] is called only where the content matters.
         */
        fun of(message: L3Message, decode: (L3Message) -> AsnNode?): MessageSummary? = when (message.layer) {
            L3Layer.LTE_RRC -> if (message.name in LTE_RRC) decode(message)?.let { rrc(message.name, it, nr = false) } else null
            L3Layer.NR_RRC -> if (message.name in NR_RRC) decode(message)?.let { rrc(message.name, it, nr = true) } else null
            L3Layer.LTE_EMM, L3Layer.LTE_ESM -> decode(message)?.let { lteNas(it.children) }?.let { MessageSummary(it.inside, it.cause) }
            L3Layer.NR_MM, L3Layer.NR_SM -> nrNas(message.pdu)?.let { MessageSummary(it.inside, it.cause) }
            L3Layer.CDMA_1X -> cdma1x(message, decode)
            L3Layer.EVDO -> evdo(message, decode)
            L3Layer.LPP -> decode(message)?.let(::lppSummary)
            L3Layer.ULP -> if (message.name == "SUPL POS") decode(message)?.let(::ulpSummary) else null
            L3Layer.PC5_RRC -> if (message.name.contains("MIB") || message.name.contains("Master Information Block")) decode(message)?.let(::pc5Summary) else null
            else -> null
        }?.takeIf { it.inside != null || it.detail != null }

        private fun cdma1x(message: L3Message, decode: (L3Message) -> AsnNode?): MessageSummary? {
            if (message.name !in setOf("Sync Channel Message", "System Parameters", "Order", "Origination", "Page Response")) return null
            val tree = decode(message) ?: return null
            val detail = when (message.name) {
                "Sync Channel Message", "System Parameters" -> {
                    val sid = tree.find("sid")?.value
                    val nid = tree.find("nid")?.value
                    if (sid != null && nid != null) "SID $sid / NID $nid" else null
                }
                "Order" -> tree.find("order")?.value
                "Origination", "Page Response" -> tree.find("serviceOption")?.value?.let { "SO $it" }
                else -> null
            }
            return MessageSummary(null, detail)
        }

        private fun lppSummary(tree: AsnNode): MessageSummary? {
            val body = tree.find("c1")?.children?.firstOrNull() ?: return null
            val ieRoot = body.find("c1")?.children?.firstOrNull() ?: body
            val methods = ieRoot.children.mapNotNull { child ->
                LPP_METHODS.firstOrNull { child.name.startsWith(it.first) }?.second
            }.distinct()
            return MessageSummary(null, methods.joined())
        }

        private fun ulpSummary(tree: AsnNode): MessageSummary? {
            val list = tree.find("lPPPayload")?.children.orEmpty()
            val names = list.mapNotNull { item ->
                item.find("c1")?.children?.firstOrNull()?.name?.let { LPP_CHOICE_NAMES[it] ?: it }
            }
            return MessageSummary(names.joined(";"), null)
        }

        private fun pc5Summary(tree: AsnNode): MessageSummary? {
            val cov = tree.find("inCoverage-r12")?.value ?: tree.find("inCoverage-r14")?.value ?: tree.find("inCoverage-r16")?.value
            val dfn = tree.find("directFrameNumber-r12")?.value ?: tree.find("directFrameNumber-r14")?.value ?: tree.find("directFrameNumber-r16")?.value
            val parts = listOfNotNull(cov?.let { if (it == "true") "in coverage" else "out of coverage" }, dfn?.let { "DFN $it" })
            return MessageSummary(null, parts.joined(", "))
        }

        private val LPP_METHODS = listOf(
            "a-gnss-" to "A-GNSS", "otdoa-" to "OTDOA", "ecid-" to "ECID", "sensor-" to "Sensor",
            "tbs-" to "TBS", "wlan-" to "WLAN", "bt-" to "BT",
            "nr-ECID-" to "NR-ECID", "nr-Multi-RTT-" to "NR-Multi-RTT",
            "nr-DL-AoD-" to "NR-DL-AoD", "nr-DL-TDOA-" to "NR-DL-TDOA",
            "nr-UL-" to "NR-UL", "nr-DL-AIML-" to "NR-DL-AIML",
        )

        private val LPP_CHOICE_NAMES = mapOf(
            "requestCapabilities" to "Request Capabilities",
            "provideCapabilities" to "Provide Capabilities",
            "requestAssistanceData" to "Request Assistance Data",
            "provideAssistanceData" to "Provide Assistance Data",
            "requestLocationInformation" to "Request Location Information",
            "provideLocationInformation" to "Provide Location Information",
            "abort" to "Abort",
            "error" to "Error",
        )

        private fun evdo(message: L3Message, decode: (L3Message) -> AsnNode?): MessageSummary? {
            if (message.name !in setOf("QuickConfig", "UATIAssignment", "ConnectionClose", "SessionClose")) return null
            val tree = decode(message) ?: return null
            val extra = when (message.name) {
                "QuickConfig" -> tree.find("colorCode")?.value?.let { "CC $it" }
                "UATIAssignment" -> tree.find("uati24")?.value?.let { "UATI $it" }
                "ConnectionClose", "SessionClose" -> tree.find("closeReason")?.value
                else -> null
            }
            return extra?.let { MessageSummary(null, it) }
        }

        private fun rrc(name: String, tree: AsnNode, nr: Boolean): MessageSummary {
            val inside = ArrayList<String>()
            var cause: String? = null
            // Nested content in message order: NAS messages, then the NR configuration carried by LTE.
            tree.walk { node ->
                val nas = node.name.startsWith(if (nr) "dedicatedNAS-Message" else "dedicatedInfoNAS")
                when {
                    nas && node.name.endsWith("List") || nas && node.name.contains("List-") ->
                        for (item in node.children) nasInside(item, nr)?.let { inside += it.line; cause = cause ?: it.cause }
                    nas -> nasInside(node, nr)?.let { inside += it.line; cause = cause ?: it.cause }
                    !nr && node.name.startsWith("nr-SecondaryCellGroupConfig") && filled(node) -> inside += L3.NR_PIECES.getValue('R').title
                    !nr && node.name.startsWith("nr-RadioBearerConfig") && filled(node) -> inside += L3.NR_PIECES.getValue('G').title
                    else -> return@walk true
                }
                false
            }
            val detail = when (name) {
                "System Information" -> tree.find("sib-TypeAndInfo")?.children?.mapNotNull { it.children.firstOrNull()?.name }?.joined()
                "UE Capability Enquiry" ->
                    if (nr) tree.find("ue-CapabilityRAT-RequestList")?.children?.mapNotNull { it.child("rat-Type")?.value }?.joined()
                    else tree.find("ue-CapabilityRequest")?.children?.mapNotNull { it.value }?.joined()
                "UE Capability Information" ->
                    tree.find(if (nr) "ue-CapabilityRAT-ContainerList" else "ue-CapabilityRAT-ContainerList")?.children?.mapNotNull { it.child("rat-Type")?.value }?.joined()
                "RRC Connection Request", "RRC Setup Request" -> tree.find("establishmentCause")?.value
                "RRC Connection Resume Request", "RRC Resume Request", "RRC Resume Request 1" -> tree.find("resumeCause")?.value ?: tree.find("resumeCause-r13")?.value
                "RRC Reestablishment Request" -> tree.find("reestablishmentCause")?.value
                else -> null
            }
            return MessageSummary(inside.joined(";"), detail ?: cause)
        }

        private fun List<String>.joined(with: String = ","): String? = if (isEmpty()) null else joinToString(with)

        private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

        /** A non-empty container: decoded in place (children) or left as bytes. */
        private fun filled(node: AsnNode) = node.children.isNotEmpty() || !node.value.isNullOrEmpty()

        /** Visits fields top-down; [visit] returns whether to descend into a field's children. */
        private fun AsnNode.walk(visit: (AsnNode) -> Boolean) {
            if (visit(this)) for (child in children) child.walk(visit)
        }

        /** A NAS message's own summary ("Name//Inside") and its cause. */
        private class NasLine(val name: String, val inside: String?, val cause: String?) {
            val line: String get() = name + (inside?.let { "//$it" } ?: "")
        }

        /** The NAS message in an RRC field: already decoded in place, or still bytes. */
        private fun nasInside(node: AsnNode, nr: Boolean): NasLine? {
            if (nr) {
                val bytes = node.value?.let(::bytes) ?: return if (node.children.isEmpty()) null else nrNasTree(node.children)
                return nrNas(bytes)
            }
            val parts = node.children.ifEmpty { node.value?.let(::bytes)?.let { Nas.lte(it) }?.children ?: return null }
            return lteNas(parts)
        }

        // ── LTE NAS (from NasLte's tree) ──────────────────────────────────

        private fun lteNas(parts: List<AsnNode>): NasLine? {
            fun value(name: String) = parts.firstOrNull { it.name == name }?.value
            if (parts.any { it.name == "ciphered" }) return NasLine(PROTECTED_LTE, null, null)
            parts.firstOrNull { it.name == "message" }?.let { return lteNas(it.children) }
            val session = value("protocolDiscriminator") == "EPS session management"
            val type = value("messageType")?.removePrefix("0x")?.toIntOrNull(16)
            val name = when {
                value("securityHeaderType") == "service request" -> "Service Request"
                type == null -> return null
                session -> L3.LTE_ESM[type] ?: "ESM message"
                else -> L3.LTE_EMM[type] ?: "EMM message"
            }
            val nested = parts.firstOrNull { it.name == "esmMessageContainer" }?.takeIf { it.children.isNotEmpty() }?.let { lteNas(it.children) }
                ?: parts.firstOrNull { it.name == "genericMessageContainer" }?.takeIf { it.children.isNotEmpty() }?.find("c1")?.children?.firstOrNull()?.name
                    ?.let { NasLine(LPP_CHOICE_NAMES[it] ?: it, null, null) }
                ?: parts.firstOrNull { it.name == "nasMessageContainer" }?.children?.firstOrNull { it.name == "messageType" }?.value
                    ?.substringBefore(' ')?.removePrefix("0x")?.toIntOrNull(16)?.let { NasLine(L3.SMS_TYPES[it] ?: "SMS message", null, null) }
            val cause = (value("emmCause") ?: value("esmCause"))?.let(::causeText) ?: nested?.cause
            return NasLine(name, nested?.line, cause)
        }

        /** "51 (PDN type IPv6 only allowed)" → the text, capitalised; a bare number as "#51". */
        private fun causeText(value: String): String {
            val words = value.substringAfter('(', "").substringBeforeLast(')')
            return if (words.isEmpty()) "#$value" else words.replaceFirstChar { it.uppercase() }
        }

        // ── 5G NAS (TS 24.501: only what the summary needs) ───────────────

        private fun nrNasTree(parts: List<AsnNode>): NasLine? {
            fun value(name: String) = parts.firstOrNull { it.name == name }?.value
            if (parts.any { it.name == "ciphered" }) return NasLine(PROTECTED_NR, null, null)
            parts.firstOrNull { it.name == "message" }?.let { return nrNasTree(it.children) }
            val type = value("messageType")?.removePrefix("0x")?.toIntOrNull(16) ?: return null
            val session = value("extendedProtocolDiscriminator") == "5GS session management"
            return NasLine((if (session) L3.NR_SM[type] ?: "5GSM message" else L3.NR_MM[type] ?: "5GMM message"), null, null)
        }

        private fun nrNas(message: ByteArray): NasLine? {
            fun u8(at: Int) = message.getOrNull(at)?.toInt()?.and(0xFF)
            when (u8(0)) {
                0x2E -> {
                    val type = u8(3) ?: return null
                    // Rejects, release commands and status messages start with the 5GSM cause.
                    val cause = if (type in setOf(0xC3, 0xCA, 0xCD, 0xD2, 0xD3, 0xD6)) u8(4)?.let { NR_SM_CAUSES[it] ?: "#$it" } else null
                    return NasLine(L3.NR_SM[type] ?: "5GSM message", null, cause)
                }
                0x7E -> {
                    val security = (u8(1) ?: return null) and 0x0F
                    if (security == 2 || security == 4) return NasLine(PROTECTED_NR, null, null)
                    // Integrity only: the plain message follows the MAC and sequence number.
                    if (security != 0) return if (message.size > 7) nrNas(message.copyOfRange(7, message.size)) else null
                    val type = u8(2) ?: return null
                    val name = L3.NR_MM[type] ?: "5GMM message"
                    return when (type) {
                        // Transport messages: payload type (1: session message, 2: SMS), length, then the payload.
                        0x67, 0x68 -> {
                            val length = ((u8(4) ?: 0) shl 8) or (u8(5) ?: 0)
                            val whole = length > 0 && 6 + length <= message.size
                            val inner = when ((u8(3) ?: 0) and 0x0F) {
                                1 -> if (whole) nrNas(message.copyOfRange(6, 6 + length)) else null
                                // SMS: discriminator 9 with the transaction ID, then the CP message type.
                                2 -> if (whole && length >= 2 && (u8(6) ?: 0) and 0x0F == 9) NasLine(L3.SMS_TYPES[u8(7) ?: 0] ?: "SMS message", null, null) else null
                                // LPP (TS 37.355).
                                3 -> if (whole) NasLine(L3.lppMessageName(message.copyOfRange(6, 6 + length)), null, null) else null
                                else -> null
                            }
                            NasLine(name, inner?.line, inner?.cause)
                        }
                        // Rejects and status: the 5GMM cause comes first.
                        0x44, 0x4D, 0x59, 0x5F, 0x64 -> NasLine(name, null, u8(3)?.let { NR_MM_CAUSES[it] ?: "#$it" })
                        else -> NasLine(name, null, null)
                    }
                }
                else -> return null
            }
        }

        private val NR_MM_CAUSES = mapOf(
            3 to "Illegal UE", 5 to "PEI not accepted", 6 to "Illegal ME", 7 to "5GS services not allowed", 9 to "UE identity cannot be derived by the network",
            10 to "Implicitly de-registered", 11 to "PLMN not allowed", 12 to "Tracking area not allowed", 13 to "Roaming not allowed in this tracking area",
            15 to "No suitable cells in tracking area", 20 to "MAC failure", 21 to "Synch failure", 22 to "Congestion", 23 to "UE security capabilities mismatch",
            24 to "Security mode rejected, unspecified", 26 to "Non-5G authentication unacceptable", 27 to "N1 mode not allowed", 28 to "Restricted service area",
            31 to "Redirection to EPC required", 62 to "No network slices available", 65 to "Maximum number of PDU sessions reached",
            67 to "Insufficient resources for specific slice and DNN", 69 to "Insufficient resources for specific slice", 71 to "ngKSI already in use",
            72 to "Non-3GPP access to 5GCN not allowed", 73 to "Serving network not authorized", 90 to "Payload was not forwarded",
            91 to "DNN not supported or not subscribed in the slice", 92 to "Insufficient user-plane resources for the PDU session",
            95 to "Semantically incorrect message", 96 to "Invalid mandatory information", 97 to "Message type non-existent or not implemented",
            111 to "Protocol error, unspecified",
        )
        private val NR_SM_CAUSES = mapOf(
            8 to "Operator determined barring", 26 to "Insufficient resources", 27 to "Missing or unknown DNN", 28 to "Unknown PDU session type",
            29 to "User authentication or authorization failed", 31 to "Request rejected, unspecified", 32 to "Service option not supported",
            33 to "Requested service option not subscribed", 35 to "PTI already in use", 36 to "Regular deactivation", 38 to "Network failure",
            39 to "Reactivation requested", 43 to "Invalid PDU session identity", 50 to "PDU session type IPv4 only allowed",
            51 to "PDU session type IPv6 only allowed", 54 to "PDU session does not exist", 67 to "Insufficient resources for specific slice and DNN",
            68 to "Not supported SSC mode", 69 to "Insufficient resources for specific slice", 70 to "Missing or unknown DNN in a slice",
            81 to "Invalid PTI value", 82 to "Maximum data rate per UE for user-plane integrity protection is too low", 111 to "Protocol error, unspecified",
        )

        private fun bytes(hex: String): ByteArray? {
            if (hex.isEmpty() || hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
