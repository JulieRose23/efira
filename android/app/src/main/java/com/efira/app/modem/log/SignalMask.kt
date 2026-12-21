package com.efira.app.modem.log

import com.efira.app.modem.Rat
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.mtk.MtkRach
import com.efira.app.modem.mtk.MtkSignal
import com.efira.app.modem.qc.DiagEvent
import com.efira.app.modem.qc.DiagEvents
import com.efira.app.modem.qc.ImsCallLogs
import com.efira.app.modem.qc.ImsCallState
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.L3Stream
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RachLog
import com.efira.app.modem.qc.RachLogs
import com.efira.app.modem.qc.ShellLogs
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmRaw

/**
 * A log's signalling for its anonymous copy: each message masked by its protocol's rules ([RrcMask], [NasMask],
 * [GsmMask], [SipMask], [AccessMask]) under a stripped log header holding only what decoding needs. Android's own
 * reports (ShellLogs) and anything the app doesn't read stay out.
 */
internal class SignalMask(private val decoder: MessageDecoder, private val known: KnownIds) {
    private val rrc = RrcMask(decoder)

    /** A log as the pages read it: the raw log (reassembled if it came in pieces) and its decoded form. */
    class Heard(val raw: QcLogRaw, val log: ModemLog)

    /**
     * Reads signalling in order, reassembling segments and reporting a message carried by two logs once. [shannon]: the
     * Shannon decoder state, shared with the readings decoded alongside.
     */
    class Hearing(private val shannon: com.efira.app.modem.sec.SdmState = com.efira.app.modem.sec.SdmState()) {
        private val stream = L3Stream()

        fun of(raw: QcLogRaw): Heard? {
            if (ShellLogs.isShell(raw.code)) return null
            val whole = if (ownCode(raw.code)) raw else stream.next(raw) ?: return null
            val log = runCatching { QcDecode.log(whole, shannon = shannon) }.getOrNull() ?: return null
            if (log is L3Message && stream.twin(log)) return null
            return Heard(whole, log)
        }
    }

    /** Adds the identities [heard] names to [known]. */
    fun learn(heard: Heard) {
        val message = heard.log as? L3Message ?: return
        if (message.asnType == L3.MIB_LOG_TYPE || message.asnType == MtkSignal.PAGING_EVENT) return
        if (message.layer == L3Layer.SIP) return SipMask.learn(String(message.pdu, Charsets.UTF_8), known)
        // Pagings name other phones too (thousands in a drive): masked like the phone's own, but not searched for.
        val paging = message.uplink == false && message.name.startsWith("Paging")
        walk(message, Learning(message.pdu, known, own = !paging))
    }

    /** [heard] masked, its time unchanged; null when it stays out. */
    fun masked(heard: Heard, mask: IdMask): QcLogRaw? {
        val raw = heard.raw
        val out = when (val log = heard.log) {
            is RachLog -> AccessMask.rach(raw, log, mask)
            is DiagEvent -> AccessMask.event(raw, log, mask)
            // States, causes and the Reason text: no identities.
            is ImsCallState -> raw
            is L3Message -> message(raw, log, mask)?.let { QcLogRaw(raw.number, raw.at, raw.sim, raw.code, it) }
            else -> null
        }
        return out
    }

    private fun message(raw: QcLogRaw, message: L3Message, mask: IdMask): ByteArray? {
        // The modem's own word of a paging: whether and by which kind of identity. Only the bytes laid out are kept.
        if (message.asnType == MtkSignal.PAGING_EVENT) return MtkSignal.barePaging(raw.payload)
        if (message.asnType == L3.MIB_LOG_TYPE) return L3.bareMib(raw.payload) { mask.code(Rat.LTE, it) }
        if (message.layer == L3Layer.SIP) return sip(raw, SipMask.masked(String(message.pdu, Charsets.UTF_8), mask) ?: return null, mask)
        val nas = NasMask.kind(message.layer)
        val body = message.pdu.copyOf(if (nas != null) NasMask.length(message.pdu, nas, message.uplink) else message.pdu.size)
        if (!walk(message, Masking(body, mask))) return null
        // The security header the message was logged under, its MAC and sequence number zeroed as in an integrity-only one.
        val security = message.security?.let { it.copyOf().apply { fill(0, size - 5, size) } } ?: ByteArray(0)
        return head(raw, message, security.size + body.size, mask)?.plus(security)?.plus(body)
    }

    private fun walk(message: L3Message, work: Work): Boolean = when (message.layer) {
        L3Layer.LTE_RRC, L3Layer.NR_RRC, L3Layer.UMTS_RRC -> rrc.walk(message, work)
        L3Layer.GSM_RR -> GsmMask.walk(work, packet = false, message.channel, message.uplink)
        L3Layer.GSM_RMAC -> GsmMask.walk(work, packet = true, message.channel, message.uplink)
        else -> NasMask.kind(message.layer)?.let { NasMask.walk(work.data.copyOf(), it, message.uplink, work) } ?: false
    }

    // ── Log headers ───────────────────────────────────────────────────────

    /** The log header before a message, reduced to what decoding needs; null for an unknown header. */
    private fun head(raw: QcLogRaw, message: L3Message, length: Int, mask: IdMask): ByteArray? {
        val p = raw.payload
        val code = raw.code
        return when {
            code == L3.LTE_RRC || code == L3.NR_RRC -> L3.bareHeader(code, p) { mask.code(if (code == L3.LTE_RRC) Rat.LTE else Rat.NR, it) }
            // Log version and the modem's protocol release.
            code in L3.LTE_ESM_PROT_IN..L3.LTE_ESM_OUT || code in L3.LTE_EMM_PROT_IN..L3.LTE_EMM_OUT -> p.copyOf(L3.LTE_NAS_HEAD)
            code in L3.NR_SM_IN..L3.NR_SM_OUT || code in L3.NR_MM_PROT_IN..L3.NR_MM_OUT -> p.copyOf(L3.NR_NAS_HEAD)
            code == L3.GSM_RR_LOG || code == L3.GPRS_MAC_LOG -> byteArrayOf(p[0], p[1], length.toByte())
            code == L3.GPRS_NAS_LOG -> byteArrayOf(p[0], p[1], length.toByte(), (length shr 8).toByte())
            code == L3.UMTS_NAS_LOG -> byteArrayOf(p[0], length.toByte(), (length shr 8).toByte(), 0, 0)
            code == L3.WCDMA_RRC_LOG -> wcdma(p, length, mask)
            MtkSignal.isSignal(code) -> MtkSignal.bareHead(MtkSignal.head(raw)) { lte, pci -> mask.code(if (lte) Rat.LTE else Rat.NR, pci) }
            SdmRaw.isSignal(code) -> SdmDecode.bareHead(raw, message.layer, length)
            else -> null
        }
    }

    /** 0x412F header: channel, length, UARFCN and scrambling code (newer form); a block number before a block. */
    private fun wcdma(p: ByteArray, length: Int, mask: IdMask): ByteArray? {
        val type = p[0].toInt() and 0xFF
        val newer = type in 0x80..0x8A || type == 0xF0
        val size = if (newer) 8 else 4
        val block = p.size - size - length == 1
        if (p.size < size + length) return null
        val out = p.copyOf(size)
        out[1] = 0
        val told = length + if (block) 1 else 0
        out[2] = told.toByte()
        out[3] = (told shr 8).toByte()
        if (newer) {
            val psc = (p[6].toInt() and 0xFF) or ((p[7].toInt() and 0xFF) shl 8)
            val masked = if (psc < 512) mask.code(Rat.WCDMA, psc) else 0
            out[6] = masked.toByte()
            out[7] = (masked shr 8).toByte()
        }
        return if (block) out + p[size] else out
    }

    private fun sip(raw: QcLogRaw, text: String, mask: IdMask): ByteArray? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val p = raw.payload
        return when {
            raw.code == L3.IMS_SIP -> {
                val call = com.efira.app.modem.SipText(text).callId.orEmpty().toByteArray(Charsets.UTF_8)
                val head = ByteArray(16)
                head[0] = 1
                head[1] = p[1]
                head[3] = call.size.toByte()
                for (at in intArrayOf(4, 6)) {
                    head[at] = bytes.size.toByte()
                    head[at + 1] = (bytes.size shr 8).toByte()
                }
                head + call + bytes
            }
            MtkSignal.isSignal(raw.code) -> byteArrayOf(1, p[1]) + bytes
            SdmRaw.isSignal(raw.code) -> byteArrayOf(p[0], p[1], p[2], bytes.size.toByte(), (bytes.size shr 8).toByte(), 0, 0) + bytes
            else -> null
        }
    }

    // ── The check ─────────────────────────────────────────────────────────

    /** What a masked log, decoded on its own, still reveals; null when nothing. */
    fun leak(raw: QcLogRaw, bits: BitScan): String? {
        val heard = Hearing().of(raw) ?: return "signalling of another kind"
        when (val log = heard.log) {
            is RachLog -> if (raw.code in RachLogs.NR_MAC_TRIGGER..RachLogs.NR_MAC_ATTEMPT || raw.code in LTE_RACH) return "the modem's own random access"
            is DiagEvent, is ImsCallState -> Unit
            is L3Message -> {
                if (log.layer == L3Layer.SIP) {
                    SipMask.leak(String(log.pdu, Charsets.UTF_8))?.let { return it }
                } else if (log.asnType != L3.MIB_LOG_TYPE && log.asnType != MtkSignal.PAGING_EVENT) {
                    val looking = Looking(log.pdu, known)
                    if (!walk(log, looking)) return "a message that does not decode"
                    looking.found?.let { return it }
                }
            }
            else -> return "signalling of another kind"
        }
        return "an identity in a message's bits".takeIf { bits.finds(raw.payload) }
    }

    companion object {
        private val LTE_RACH = setOf(
            RachLogs.MAC_TRIGGER, RachLogs.MAC_ATTEMPT, RachLogs.ML1_MSG1, RachLogs.ML1_MSG2, RachLogs.ML1_MSG3, RachLogs.ML1_MSG4,
            RachLogs.NB_ML1_MSG1, RachLogs.NB_ML1_MSG2, RachLogs.NB_ML1_MSG3, RachLogs.NB_ML1_MSG4,
        )

        /** A log under one of the app's own codes, decoded on its own (QcDecode.log). */
        private fun ownCode(code: Int) = MtkRach.isRach(code) || MtkSignal.isSignal(code) || code == DiagEvents.CODE ||
            code == ImsCallLogs.CODE || code != L3.UMTS_NAS_LOG && SdmRaw.isSignal(code)
    }
}

/**
 * Finds identities at any bit offset of a message: [patterns] by width (28 to 64 bits) from [KnownIds.patterns], cell
 * identities as wide as an ECI (28) and NCI (36), the phone's own numbers as messages encode them.
 */
internal class BitScan(patterns: Map<Int, Set<Long>>) {
    private val widths = patterns.filterValues { it.isNotEmpty() }.keys.filter { it in 16..64 }.sorted().toIntArray()
    private val sets = Array(widths.size) { patterns.getValue(widths[it]).toLongArray().apply { sort() } }

    /** For each 16-bit ending, a bitmask of [widths] indices with a pattern ending so; few windows pass this filter. */
    private val ends = LongArray(0x10000).also { ends ->
        sets.forEachIndexed { index, set -> set.forEach { val end = (it and 0xFFFF).toInt(); ends[end] = ends[end] or (1L shl index) } }
    }

    fun finds(data: ByteArray): Boolean {
        if (widths.isEmpty()) return false
        var window = 0L
        for (at in 0 until data.size * 8) {
            window = (window shl 1) or (data[at ushr 3].toInt() shr (7 - (at and 7)) and 1).toLong()
            var which = ends[(window and 0xFFFF).toInt()]
            while (which != 0L) {
                val index = java.lang.Long.numberOfTrailingZeros(which)
                which = which and (which - 1)
                val width = widths[index]
                if (at >= width - 1 && sets[index].binarySearch(if (width == 64) window else window and ((1L shl width) - 1)) >= 0) return true
            }
        }
        return false
    }
}
