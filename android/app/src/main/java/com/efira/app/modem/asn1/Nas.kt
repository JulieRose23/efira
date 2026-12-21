package com.efira.app.modem.asn1

/**
 * Receives a NAS message's fields as they are read, with their offsets (octets from the message start), for code that
 * edits them in place. Discriminators, types, IEIs and lengths are not reported: they are structure.
 */
internal interface NasTrace {
    /** An element's value. */
    fun element(name: String, at: Int, size: Int)

    /** A half-octet value: the [upper] nibble or the lower. */
    fun half(name: String, at: Int, upper: Boolean)

    /** The message was parsed up to [at]; the rest is unknown. */
    fun end(at: Int)

    /** Parsing finished normally; without this call it stopped at something that didn't fit the message. */
    fun done()

    /** The same for a message nested [by] octets into another. */
    fun shifted(by: Int): NasTrace = object : NasTrace {
        override fun element(name: String, at: Int, size: Int) = this@NasTrace.element(name, at + by, size)
        override fun half(name: String, at: Int, upper: Boolean) = this@NasTrace.half(name, at + by, upper)
        override fun end(at: Int) = this@NasTrace.end(at + by)
        override fun done() = this@NasTrace.done()
    }
}

/**
 * NAS message decoding: LTE (TS 24.301) fully by NasLte; 5G (TS 24.501) fully by NasNr.
 */
object Nas {
    /** Decodes an LTE NAS message (NasLte); [uplink] where the log gives the direction. */
    fun lte(message: ByteArray, uplink: Boolean? = null): AsnNode? = NasLte.decode(message, uplink)

    /** Decodes a 5G NAS message (NasNr). */
    fun nr(message: ByteArray): AsnNode? = NasNr.decode(message)

    /**
     * Whether [message] is a plain LTE NAS message of a known type that decodes to its end with no element left as
     * bytes. Bytes after a security header that only look like a message (ciphertext) fail one of these.
     */
    fun lteWhole(message: ByteArray, uplink: Boolean?): Boolean {
        val first = message.getOrNull(0)?.toInt()?.and(0xFF) ?: return false
        val known = when {
            first and 0x0F == 0x02 -> message.getOrNull(2)?.toInt()?.and(0xFF) in com.efira.app.modem.qc.L3.LTE_ESM
            first == 0x07 -> message.getOrNull(1)?.toInt()?.and(0xFF) in com.efira.app.modem.qc.L3.LTE_EMM
            else -> false
        }
        return known && whole { NasLte.decode(message, uplink, it) }
    }

    /** The same for a plain 5G NAS message. */
    fun nrWhole(message: ByteArray): Boolean {
        val known = when (message.getOrNull(0)?.toInt()?.and(0xFF)) {
            0x2E -> message.getOrNull(3)?.toInt()?.and(0xFF) in com.efira.app.modem.qc.L3.NR_SM
            0x7E -> message.getOrNull(1)?.toInt()?.and(0x0F) == 0 && message.getOrNull(2)?.toInt()?.and(0xFF) in com.efira.app.modem.qc.L3.NR_MM
            else -> false
        }
        return known && whole { NasNr.decode(message, it) }
    }

    private fun whole(decode: (NasTrace) -> AsnNode?): Boolean {
        var done = false
        val trace = object : NasTrace {
            override fun element(name: String, at: Int, size: Int) = Unit
            override fun half(name: String, at: Int, upper: Boolean) = Unit
            override fun end(at: Int) = Unit
            override fun done() {
                done = true
            }
        }
        val tree = try {
            decode(trace)
        } catch (_: RuntimeException) {
            null
        } ?: return false
        return done && !tree.unread()
    }

    private fun AsnNode.unread(): Boolean = name == "informationElements" || name.startsWith("element 0x") || children.any { it.unread() }

    /**
     * The tree of a message logged readable after its security header [security]: the header's fields as the decoder
     * gives them (security header type, MAC, sequence number), then [message]'s fields under "message", as for an
     * integrity-only message.
     */
    fun secured(security: ByteArray, message: AsnNode, lte: Boolean, uplink: Boolean?): AsnNode {
        val header = (if (lte) NasLte.decode(security, uplink) else NasNr.decode(security)) ?: return message
        return AsnNode(header.name, null, header.children.filter { it.name != "ciphered" } + AsnNode("message", null, message.children))
    }
}
