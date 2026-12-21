package com.efira.app.modem.qc

/**
 * The LTE cell a SIM last camped on, from its own signalling: the SIB1 read there (0xB0C0: PCI and EARFCN in the log
 * header, cell identity and TAC in the message) and the MIB logged with it (0xB0C1: bandwidth, if from the same cell).
 *
 * Needed in limited service, where QMI's system info names the camped cell (identity, PLMN, TAC) but not its channel.
 * Seen on an X52 locked to 262 23 with an o2 SIM: cell location says "no network found", the aggregation info
 * returns SIM 2's PCell for both SIMs, and the RF band info keeps the band from before the lock. A SIB1 is taken only
 * for the cell the system info names, never one left over from an earlier cell.
 */
class HeardCell(
    val pci: Int, val earfcn: Int, val cellId: Long, val tac: Int, val bandwidthMhz: Double?,
    /** The first PLMN in the SIB1 (the cell's own), for when nothing else names it (an iPhone trace, [IphoneTrace]). */
    val network: NasPlmn? = null,
) {
    companion object {
        /** True when [log] (a 0xB0C0 payload) is a whole SIB1. */
        fun isSib1(log: ByteArray): Boolean = sib1(log) != null

        /** The cell from [sib1Log] (0xB0C0), with bandwidth from [mibLog] (0xB0C1) if the MIB is the same cell's. */
        fun of(sib1Log: ByteArray?, mibLog: ByteArray?): HeardCell? {
            val (frame, cell) = sib1(sib1Log ?: return null) ?: return null
            val mib = mibLog?.let(L3::mibLog)?.takeIf { it.pci == frame.pci && it.earfcn == frame.arfcn }
            return HeardCell(frame.pci, frame.arfcn, cell.cellId, cell.tac, mib?.prbs?.let(::mhz), cell.network)
        }

        /** The log header and the SIB1 fields (TAC, cell identity, first PLMN); null for anything else. */
        private fun sib1(log: ByteArray): Pair<L3.RrcFrame, Access>? {
            val frame = L3.lteFrame(log) ?: return null
            if (frame.mark(log) != 0 || L3.lteChannel(frame.version, frame.pdu) != "BCCH-DL-SCH") return null
            val cell = cellAccess(log.copyOfRange(frame.messageAt, frame.messageAt + frame.length)) ?: return null
            return frame to cell
        }

        /**
         * BCCH-DL-SCH-Message → SIB1 → cellAccessRelatedInfo (TS 36.331, unaligned PER): c1, then SIB1 of c1; SIB1's
         * three optional-field bits (p-Max, tdd-Config, nonCriticalExtension); csg-Identity's; the PLMN list (1–6, each
         * an optional 3-digit MCC, a 2- or 3-digit MNC and the operator-use flag; the first always has its MCC); the
         * 16-bit TAC and the 28-bit cell identity.
         */
        private fun cellAccess(pdu: ByteArray): Access? {
            val bits = Reader(pdu)
            if (bits.take(1) != 0L || bits.take(1) != 1L) return null
            bits.take(3 + 1)
            val networks = bits.take(3).toInt() + 1
            var first: NasPlmn? = null
            repeat(networks) { index ->
                val mcc = if (bits.take(1) == 1L) (0 until 3).map { bits.take(4) } else null
                val mnc = (0 until if (bits.take(1) == 1L) 3 else 2).map { bits.take(4) }
                bits.take(1)
                if (index == 0 && mcc != null && (mcc + mnc).all { it <= 9 }) first = NasPlmn(mcc.joinToString(""), mnc.joinToString(""))
            }
            val tac = bits.take(16).toInt()
            val cellId = bits.take(28)
            return if (bits.ok) Access(tac, cellId, first) else null
        }

        private class Access(val tac: Int, val cellId: Long, val network: NasPlmn?)

        private fun mhz(prbs: Int): Double = when (prbs) {
            6 -> 1.4
            15 -> 3.0
            else -> prbs / 5.0
        }
    }

    /** Bit reader, MSB of the first byte first; [ok] turns false once a read runs past the end. */
    private class Reader(private val bytes: ByteArray) {
        private var at = 0
        var ok = true
            private set

        fun take(count: Int): Long {
            if (at + count > bytes.size * 8) ok = false
            var value = 0L
            repeat(count) {
                val byte = bytes.getOrNull(at ushr 3)?.toInt() ?: 0
                value = (value shl 1) or ((byte shr (7 - (at and 7))) and 1).toLong()
                at++
            }
            return value
        }
    }
}
