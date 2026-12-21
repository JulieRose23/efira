package com.efira.app.modem.qc

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.mtk.MtkSignal
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmRaw

/**
 * Fields a modem's log gives about a signalling message besides the message itself. Snapdragon: log version, RRC
 * release, cell, frame and channel (as in "LTE RRC OTA Packet": version, LTE RRC Release, NR RRC Release, phyCellId,
 * freq, sfn, pduNum), plus bearer, SIB mask and length. Shannon: the modem's own time ("TickTime"), direction and
 * channel.
 *
 * The header is the log's bytes before the message ([L3Message.head]). Shannon's "TickTime" is the SDM header time,
 * passed beside the message since helper v34 ([L3Message.tick]).
 */
object MessageHeaders {
    /** Null if the log has no header or it was not kept (logs read by an older app version keep them all). */
    fun of(message: L3Message): AsnNode? {
        val head = message.head ?: return null
        return when {
            MtkSignal.isSignal(message.log) -> mediatek(message, head)
            message.log != L3.UMTS_NAS_LOG && SdmRaw.isSignal(message.log) -> SdmDecode.header(message, head)
            message.log == L3.LTE_RRC -> lteRrc(message, head)
            message.log == L3.NR_RRC -> nrRrc(message, head)
            message.log in L3.LTE_ESM_PROT_IN..L3.LTE_ESM_OUT || message.log in L3.LTE_EMM_PROT_IN..L3.LTE_EMM_OUT -> lteNas(message, head)
            message.log in L3.NR_SM_IN..L3.NR_SM_OUT || message.log in L3.NR_MM_PROT_IN..L3.NR_MM_OUT -> nrNas(message, head)
            message.log in setOf(L3.EVDO_SIG_FWD, L3.EVDO_SIG_REV, L3.EVDO_SIG_CTRL, L3.EVDO_SIG_ACCESS, L3.EVDO_SIG_TRAFFIC) -> evdo(message, head)
            message.log == L3.CGPS_REP_SVR_TX || message.log == L3.CGPS_REP_SVR_RX -> cgps(message, head)
            else -> null
        }
    }

    internal fun field(name: String, value: Any) = AsnNode(name, value.toString(), emptyList())

    internal fun direction(message: L3Message): AsnNode? = message.uplink?.let { field("Direction", if (it) "Uplink" else "Downlink") }

    /** A header with only direction and channel, for logs without a header of their own. */
    internal fun plain(title: String, message: L3Message): AsnNode =
        AsnNode(title, null, listOfNotNull(direction(message), message.channel?.let { field("Channel", it) }))

    /** MediaTek: direction and channel; a Dimensity record also gives the cell and its own channel number. */
    private fun mediatek(message: L3Message, head: ByteArray): AsnNode {
        val plain = plain("MediaTek ${title(message)}", message)
        val id = MtkSignal.otaId(head) ?: return plain
        return AsnNode(plain.name, null, plain.children + listOfNotNull(
            field("Message Identifier", id), message.pci?.let { field("phyCellId", it) }, message.arfcn?.let { field("freq", it) }, field("length", message.pdu.size),
        ))
    }

    private fun title(message: L3Message): String = when (message.layer) {
        L3Layer.LTE_RRC -> "LTE RRC OTA Packet"
        L3Layer.NR_RRC -> "NR RRC OTA Packet"
        L3Layer.LTE_EMM -> "LTE NAS EMM Message"
        L3Layer.LTE_ESM -> "LTE NAS ESM Message"
        L3Layer.NR_MM, L3Layer.NR_SM -> "NR NAS Message"
        L3Layer.LPP -> "LPP Message"
        L3Layer.ULP -> "SUPL ULP PDU"
        L3Layer.PC5_RRC -> "PC5 Sidelink RRC"
        else -> "${message.layer.label} Message"
    }

    private fun u8(b: ByteArray, at: Int) = b[at].toInt() and 0xFF
    private fun u16(b: ByteArray, at: Int) = u8(b, at) or (u8(b, at + 1) shl 8)
    private fun u32(b: ByteArray, at: Int) = (u16(b, at).toLong() or (u16(b, at + 2).toLong() shl 16))

    /** A release in two bytes: the release, then two version nibbles; 0x10 0x10 is "16.1.0". */
    private fun release(b: ByteArray, at: Int): String = "${u8(b, at)}.${u8(b, at + 1) shr 4}.${u8(b, at + 1) and 0x0F}"

    /**
     * 0xB0C0 (layouts by version in [L3.lteFrame]): version, LTE release, NR release (version 25+), bearer, PCI,
     * EARFCN, frame (subframe in the low 4 bits, SFN above), PDU number, mask of the SIBs in a System Information
     * (version 5+), length.
     */
    private fun lteRrc(message: L3Message, b: ByteArray): AsnNode? {
        if (b.size < 10) return null
        val version = u8(b, 0)
        val pciAt = if (version >= 25) 6 else 4
        val wide = version >= 8
        val frameAt = pciAt + 2 + if (wide) 4 else 2
        val pduAt = frameAt + 2
        if (b.size <= pduAt) return null
        val frame = u16(b, frameAt)
        val mask = if (version >= 5 && b.size >= pduAt + 5) u32(b, pduAt + 1) else 0L
        return AsnNode("LTE RRC OTA Packet", null, listOfNotNull(
            field("version", version),
            field("LTE RRC Release", release(b, 1)),
            if (version >= 25) field("NR RRC Release", release(b, 3)) else null,
            field("Radio Bearer ID", u8(b, pciAt - 1)),
            field("phyCellId", u16(b, pciAt)),
            field("freq", if (wide) u32(b, pciAt + 2) else u16(b, pciAt + 2)),
            field("sfn", "${(frame shr 4) and 0x3FF}, subframe ${frame and 0x0F}"),
            field("pduNum", "${u8(b, pduAt)} (${message.channel ?: message.name})"),
            if (mask != 0L) field("SIB mask", "0x%08x".format(mask)) else null,
            field("length", message.pdu.size),
        ))
    }

    /**
     * 0xB821 ([L3.nrFrame]): version (32 bits), NR release, bearer, PCI, cell global identity (version 16+), SSB
     * NR-ARFCN, frame, PDU number, SIB mask, length. All-ones fields (no cell) are left out.
     */
    private fun nrRrc(message: L3Message, b: ByteArray): AsnNode? {
        if (b.size < 16) return null
        val version = u32(b, 0).toInt()
        val arfcnAt = if (version >= 16) 17 else 9
        val frameSize = when {
            version >= 12 -> 3
            version >= 3 -> 4
            else -> 2
        }
        val pduAt = arfcnAt + 4 + frameSize
        if (b.size <= pduAt) return null
        val pci = u16(b, 7)
        val arfcn = u32(b, arfcnAt)
        var frame = 0L
        for (index in 0 until frameSize) frame = frame or (u8(b, arfcnAt + 4 + index).toLong() shl (8 * index))
        val identity = if (version >= 16) (0 until 8).fold(0L) { all, index -> all or (u8(b, 9 + index).toLong() shl (8 * index)) } else null
        val mask = if (b.size >= pduAt + 5) u32(b, pduAt + 1) else 0L
        return AsnNode("NR5G RRC OTA Packet", null, listOfNotNull(
            field("Version", version),
            field("NR RRC Release", release(b, 4)),
            field("Radio Bearer ID", u8(b, 6)),
            if (pci != 0xFFFF) field("Physical Cell Id", pci) else null,
            identity?.takeIf { it != -1L && it != 0L }?.let { field("NR Global Cell Identity", "0x%016x".format(it)) },
            if (arfcn != 0xFFFFFFFFL) field("Frequency", arfcn) else null,
            field("Sfn", frame),
            field("Pdu Number", "${u8(b, pduAt)} (${message.channel ?: message.name})"),
            if (mask != 0L) field("SIB mask", "0x%08x".format(mask)) else null,
            field("length", message.pdu.size),
        ))
    }

    /** 0xB0E0–0xB0E3, 0xB0EA–0xB0ED: log version, then the modem's TS 24.301 release, a byte per number. */
    private fun lteNas(message: L3Message, b: ByteArray): AsnNode? {
        if (b.size < 4) return null
        val isEsm = message.log in L3.LTE_ESM_PROT_IN..L3.LTE_ESM_OUT
        val protected = message.log == L3.LTE_ESM_PROT_IN || message.log == L3.LTE_ESM_PROT_OUT ||
            message.log == L3.LTE_EMM_PROT_IN || message.log == L3.LTE_EMM_PROT_OUT
        val protocol = if (isEsm) "ESM" else "EMM"
        val kind = if (protected) "protected" else "plain"
        val way = if (message.log == L3.LTE_ESM_PROT_OUT || message.log == L3.LTE_ESM_OUT ||
            message.log == L3.LTE_EMM_PROT_OUT || message.log == L3.LTE_EMM_OUT
        ) "outgoing" else "incoming"
        return AsnNode("LTE NAS $protocol $kind OTA $way msg", null, listOf(field("Version", u8(b, 0)), field("Release Version", "${u8(b, 1)}.${u8(b, 2)}.${u8(b, 3)}")))
    }

    private fun evdo(message: L3Message, b: ByteArray): AsnNode? {
        if (b.size < com.efira.app.modem.asn1.EvdoTree.ICD_HEADER_SIZE) return null
        val flags = u8(b, 7)
        return AsnNode(
            "1xEV Signaling Header", null,
            listOf(
                field("Band Class", u8(b, 0)),
                field("Channel", u16(b, 1)),
                field("Pilot PN", u16(b, 3)),
                field("HSTR", u16(b, 5)),
                field("Reliable", (flags and 1) != 0),
                field("Fragmented", (flags and 2) != 0),
                field("App Subtype", (flags shr 5) and 7),
                field("SeqNo", u8(b, 8)),
                field("AckSeqNo", u8(b, 9)),
                field("Sync/CC Flag", u8(b, 10)),
                field("length", message.pdu.size),
            ),
        )
    }

    private fun cgps(message: L3Message, b: ByteArray): AsnNode? {
        val dir = if (message.log == L3.CGPS_REP_SVR_TX) "TX (UL)" else "RX (DL)"
        val fields = when {
            b.size == 16 -> listOf(
                field("Direction", dir),
                field("Version", u32(b, 0)),
                field("Link Type", u32(b, 4)),
                field("Session ID", "0x%08x".format(u32(b, 8))),
                field("length", message.pdu.size),
            )
            b.size == 4 -> listOf(
                field("Direction", dir),
                field("Sub-ID", u8(b, 0)),
                field("Source", u8(b, 1)),
                field("length", message.pdu.size),
            )
            else -> return null
        }
        return AsnNode("CGPS Report Server $dir", null, fields)
    }

    /** 0xB800, 0xB801, 0xB808–0xB80B: log version (32 bits), then the modem's TS 24.501 release, a byte per number. */
    private fun nrNas(message: L3Message, b: ByteArray): AsnNode? {
        if (b.size < L3.NR_NAS_HEAD) return null
        val isSm = message.log == L3.NR_SM_IN || message.log == L3.NR_SM_OUT
        val protected = message.log == L3.NR_MM_PROT_IN || message.log == L3.NR_MM_PROT_OUT
        val protocol = if (isSm) "SM5G" else "MM5G"
        val kind = if (protected) "Protected" else "Plain"
        val way = if (message.log == L3.NR_SM_OUT || message.log == L3.NR_MM_PROT_OUT || message.log == L3.NR_MM_OUT) "Outgoing" else "Incoming"
        return AsnNode("NR5G NAS $protocol $kind OTA $way Msg", null, listOf(field("Version", u32(b, 0)), field("Release Version", "${u8(b, 4)}.${u8(b, 5)}.${u8(b, 6)}")))
    }
}
