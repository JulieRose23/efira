package com.efira.app.modem.asn1

/**
 * Made-up NAS messages that nest without end, each [depth] levels deep, and a runner on a thread with a small stack
 * (256 KB), on which a decoder or mask that follows them all overflows.
 */
internal object NestedNas {
    private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun u16(n: Int) = byteArrayOf((n shr 8).toByte(), n.toByte())

    /** 5G DL NAS transport, multiple payloads whose entry holds multiple payloads, and so on; a 5GSM message last. */
    fun payloads(depth: Int): ByteArray {
        var inner = bytes("2e 01 01 c7")
        repeat(depth) {
            val entry = byteArrayOf(if (it == 0) 0x01 else 0x0F) + inner
            inner = byteArrayOf(1) + u16(entry.size) + entry
        }
        return bytes("7e 00 68 0f") + u16(inner.size) + inner
    }

    /** 5G DL NAS transport whose N1 SM information holds a DL NAS transport, and so on. */
    fun sessionTransports(depth: Int): ByteArray {
        var b = bytes("2e 01 01 c7")
        repeat(depth) { b = bytes("7e 00 68 01") + u16(b.size) + b }
        return b
    }

    /** 5G integrity protected message holding an integrity protected message, and so on. */
    fun protectedNr(depth: Int): ByteArray {
        var b = bytes("7e 00 68 01 0004 2e 01 01 c7")
        repeat(depth) { b = bytes("7e 01 00000000 00") + b }
        return b
    }

    /** 5G registration request whose NAS message container holds a registration request, and so on. */
    fun containers(depth: Int): ByteArray {
        var b = bytes("7e 00 41 09 0001 f0")
        repeat(depth) { b = bytes("7e 00 41 09 0001 f0 71") + u16(b.size) + b }
        return b
    }

    /** LTE attach request whose ESM message container holds an attach request, and so on. */
    fun attaches(depth: Int): ByteArray {
        var b = bytes("02 01 d0 31")
        repeat(depth) { b = bytes("07 41 71 02 f6 00 02 e0 e0") + u16(b.size) + b }
        return b
    }

    /** LTE integrity protected message holding an integrity protected message, and so on. */
    fun protectedLte(depth: Int): ByteArray {
        var b = bytes("07 52 00")
        repeat(depth) { b = bytes("17 00000000 00") + b }
        return b
    }

    /** Runs [block] on a thread with a 256 KB stack and rethrows what it threw. */
    fun onSmallStack(block: () -> Unit) {
        var failure: Throwable? = null
        val thread = Thread(null, {
            try {
                block()
            } catch (e: Throwable) {
                failure = e
            }
        }, "small stack", 256 * 1024)
        thread.start()
        thread.join()
        failure?.let { throw AssertionError("threw on a 256 KB stack", it) }
    }
}
