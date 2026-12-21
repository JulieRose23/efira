package com.efira.app.modem.qc

import com.efira.app.modem.Rat

/*
 * Decoders for the QMI NAS answers of a round ([QmiReads]), reduced to what [QmiRound] builds a SIM's cells from.
 * Layouts are the service's own.
 *
 * Each value is read independently ([QmiReply.read]): one the modem lays out differently or truncates is simply
 * unknown, and the rest of the answer still stands. A "not measured" marker becomes null, never the marker value.
 */

/** A network by its digits: MCC and MNC (2 or 3 digits). */
data class NasPlmn(val mcc: String, val mnc: String)

/** A level in tenths; null for "not measured" (the lowest 16-bit value). */
private fun QmiValue.tenths(): Double? = i16().takeIf { it != Short.MIN_VALUE.toInt() }?.let { it / 10.0 }

/** A whole 16-bit level; null for "not measured". */
private fun QmiValue.level(): Int? = i16().takeIf { it != Short.MIN_VALUE.toInt() }

/**
 * A PLMN as 3 bytes of BCD nibbles (3GPP TS 24.008): MCC 2-1, MNC 3 with MCC 3, MNC 2-1; an absent MNC 3 is 0xF.
 * MCC 000 means none: the modem left the field empty (see [NasLocation.Nr]).
 */
internal fun bcdPlmn(bytes: ByteArray): NasPlmn? {
    if (bytes.size != 3) return null
    val halves = bytes.flatMap { listOf(it.toInt() and 0x0F, (it.toInt() shr 4) and 0x0F) }
    val mcc = listOf(halves[0], halves[1], halves[2])
    val mnc = listOf(halves[4], halves[5]) + listOf(halves[3]).filter { it != 0x0F }
    if ((mcc + mnc).any { it > 9 } || mcc.all { it == 0 }) return null
    return NasPlmn(mcc.joinToString(""), mnc.joinToString(""))
}

private fun QmiValue.bcdPlmn(): NasPlmn? = bcdPlmn(bytes(3))

/** A PLMN as text: 3 digits and 3 more, 0xFF as the third digit of a 2-digit MNC. MCC 000 means none. */
private fun QmiValue.textPlmn(): NasPlmn? {
    fun digits(): String? = bytes(3).takeWhile { it != 0xFF.toByte() }.map { (it.toInt() and 0xFF).toChar() }.joinToString("")
        .takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    val mcc = digits()
    val mnc = digits()
    return if (mcc != null && mnc != null && mcc != "000") NasPlmn(mcc, mnc) else null
}

/**
 * System info (0x004D): per technology, whether the SIM has service and what the modem knows of the camped cell; for
 * NR also the cell's channel and identity, in TLVs of their own.
 */
class NasSystem private constructor(
    private val service: Map<Rat, Int>,
    private val camps: Map<Rat, Camp>,
    /** A PLMN given outside the per-technology parts (TLV 0x5F): the last resort for a cell's network. */
    val network: NasPlmn?,
    val nrPci: Int?,
    val nrArfcn: Long?,
    val nrTac: Int?,
    val nrCellId: Long?,
) {
    /** One technology's camped cell, as far as the system info goes. */
    class Camp(
        /** Registration domain: 1 CS only, 2 PS only, 3 both, 4 camped only; 0 none. */
        val domain: Int?,
        val network: NasPlmn?,
        /** Not given for NR, whose longer cell identity has its own TLV ([nrCellId]). */
        val cellId: Long?,
        /** Tracking area code (LTE) or NID (CDMA). */
        val tac: Int?,
        /** GSM only: the cell supports EDGE. */
        val egprs: Boolean?,
        /** CDMA2000 System ID (SID). */
        val sid: Int? = null,
    )

    fun camp(rat: Rat): Camp? = camps[rat]

    fun inService(rat: Rat): Boolean = service[rat] == IN_SERVICE

    /**
     * Camped on a cell of the technology without registration: limited service (a network the SIM may not use, e.g. a
     * PLMN lock to one that rejects it; emergency calls only). The modem still names and measures the cell.
     */
    fun limited(rat: Rat): Boolean = service[rat].let { it == LIMITED || it == LIMITED_REGIONAL }

    companion object {
        const val IN_SERVICE = 2
        private const val LIMITED = 1
        private const val LIMITED_REGIONAL = 3

        /** Technologies with the TLV types of their service status and their cell. */
        private val TECHNOLOGIES = listOf(
            Triple(Rat.CDMA, 0x10, 0x15),
            Triple(Rat.EVDO, 0x11, 0x16),
            Triple(Rat.GSM, 0x12, 0x17),
            Triple(Rat.WCDMA, 0x13, 0x18),
            Triple(Rat.LTE, 0x14, 0x19),
            Triple(Rat.NR, 0x4A, 0x4B),
        )

        fun of(reply: QmiReply): NasSystem {
            val service = LinkedHashMap<Rat, Int>()
            val camps = LinkedHashMap<Rat, Camp>()
            for ((rat, status, cell) in TECHNOLOGIES) {
                reply.read(status) { u8() }?.let { service[rat] = it }
                reply.read(cell) { readCamp(rat) }?.let { camps[rat] = it }
            }
            return NasSystem(
                service, camps,
                network = reply.read(0x5F) { skip(1); textPlmn() },
                nrPci = reply.read(0x54) { u16() },
                nrArfcn = reply.read(0x60) { u32() },
                nrTac = reply.read(0x50) { bigEndian(3).also { end() } },
                nrCellId = reply.read(0x5E) { u64() },
            )
        }

        /**
         * The common part is a row of fields, each preceded by a validity byte: domain, cell capability, roaming,
         * "forbidden", location area, cell identity, last rejection (two bytes), network. LTE adds its TAC, GSM EDGE.
         */
        private fun QmiValue.readCamp(rat: Rat): Camp {
            fun <T> optional(read: QmiValue.() -> T): T? = (u8() == 1).let { held -> read().takeIf { held } }
            if (rat == Rat.CDMA) {
                val domain = optional { u8() }
                skip(8) // srv_cap, roam, forbidden, prl_match
                skip(6) // p_rev, bs_p_rev, ccs
                val sysId = if (left >= 5) optional { u16() to u16() } else null
                val baseId = if (left >= 11) optional { u16().also { skip(8) } } else null // base_id, lat, lon
                if (left >= 3) skip(3) // packet_zone
                val network = if (left >= 7) optional { textPlmn() } else null
                return Camp(domain, network, baseId?.toLong(), sysId?.second, null, sid = sysId?.first)
            }
            if (rat == Rat.EVDO) {
                val domain = optional { u8() }
                return Camp(domain, null, null, null, null)
            }
            val domain = optional { u8() }
            skip(6) // cell capability, roaming, "forbidden"
            skip(3) // location area: taken from the cell location info where needed
            val cellId = optional { u32() }
            skip(3)
            val network = optional { textPlmn() }
            val tac = if (rat == Rat.LTE && left >= 3) optional { u16() } else null
            val egprs = if (rat == Rat.GSM && left >= 2) optional { flag() } else null
            return Camp(domain, network, cellId.takeIf { rat != Rat.NR }, tac, egprs)
        }
    }
}

/** Signal info (0x004F): the serving cell's levels, in whole dB except the SNRs and Ec/Io. */
class NasSignal private constructor(
    val gsmRssi: Int?,
    val lteRssi: Int?,
    val lteRsrq: Int?,
    val lteRsrp: Int?,
    val lteSnr: Double?,
    val nrRsrp: Int?,
    val nrRsrq: Int?,
    val nrSnr: Double?,
    val cdmaRssi: Int? = null,
    val cdmaEcio: Double? = null,
    val evdoRssi: Int? = null,
    val evdoEcio: Double? = null,
    val evdoSinr: Double? = null,
    val evdoIo: Int? = null,
) {
    companion object {
        /** QMI HDR SINR levels 0..8 mapped to nominal dB. */
        private val HDR_SINR_DB = doubleArrayOf(-9.0, -6.0, -4.5, -3.0, -2.0, 1.0, 3.0, 6.0, 9.0)

        private fun ecioHalfDb(raw: Int): Double? =
            raw.takeIf { it != Short.MIN_VALUE.toInt() && it in -64..64 }?.let { if (it > 0) -it / 2.0 else it / 2.0 }

        /** [signal] without LTE's or NR's levels ([keepLte], [keepNr] false), for a set that is not a measurement. */
        fun of(signal: NasSignal, keepLte: Boolean, keepNr: Boolean): NasSignal = NasSignal(
            signal.gsmRssi,
            signal.lteRssi.takeIf { keepLte }, signal.lteRsrq.takeIf { keepLte }, signal.lteRsrp.takeIf { keepLte }, signal.lteSnr.takeIf { keepLte },
            signal.nrRsrp.takeIf { keepNr }, signal.nrRsrq.takeIf { keepNr }, signal.nrSnr.takeIf { keepNr },
            signal.cdmaRssi, signal.cdmaEcio,
            signal.evdoRssi, signal.evdoEcio, signal.evdoSinr, signal.evdoIo,
        )

        fun of(reply: QmiReply): NasSignal {
            // LTE's four levels share one TLV, NR's RSRP and SNR another: each set is read whole or not at all.
            val lte = reply.read(0x14) { Triple(i8(), i8(), i16()) to tenths() }
            val nr = reply.read(0x17) { level() to tenths() }
            val cdma = reply.read(0x10) { i8().takeIf { it in -125..-15 } to ecioHalfDb(i16()) }
            val evdo = reply.read(0x11) {
                val rssi = i8().takeIf { it in -125..-15 }
                val ecio = ecioHalfDb(i16())
                val sinr = u8().let { HDR_SINR_DB.getOrNull(it) }
                val io = if (left >= 4) i32().takeIf { it in -125..-15 } else null
                arrayOf<Any?>(rssi, ecio, sinr, io)
            }
            return NasSignal(
                gsmRssi = reply.read(0x12) { i8() },
                lteRssi = lte?.first?.first, lteRsrq = lte?.first?.second, lteRsrp = lte?.first?.third, lteSnr = lte?.second,
                nrRsrp = nr?.first, nrRsrq = reply.read(0x18) { level() }, nrSnr = nr?.second,
                cdmaRssi = cdma?.first, cdmaEcio = cdma?.second,
                evdoRssi = evdo?.get(0) as Int?, evdoEcio = evdo?.get(1) as Double?,
                evdoSinr = evdo?.get(2) as Double?, evdoIo = evdo?.get(3) as Int?,
            )
        }
    }
}

/**
 * Cell location info (0x0043): the serving cell with its identity, and every cell the modem measures, on the serving
 * channel and the other monitored channels.
 */
class NasLocation private constructor(
    val lte: Lte?,
    /** Other LTE channels the modem measures, each with its cells. */
    val lteElsewhere: List<LteChannel>,
    /** Round trip in microseconds, not the standard's timing advance index. */
    val lteTimingAdvanceUs: Int?,
    val nrArfcn: Long?,
    val nr: Nr?,
    val wcdma: Wcdma?,
    val gsm: Gsm?,
    val cdma: Cdma? = null,
) {
    /** A measured LTE cell: levels in 0.1 dB steps. */
    class LteCell(val pci: Int, val rsrq: Double, val rsrp: Double, val rssi: Double)

    /**
     * The serving LTE cell; [cells] are its channel's cells, itself included. [tac]: null by the rule in [Nr]. [idle]:
     * the modem's own flag, false while RRC is connected; it flipped within 0.3 s of an RRC Connection Release.
     */
    class Lte(val network: NasPlmn?, val tac: Int?, val cellId: Long, val earfcn: Int, val pci: Int, val cells: List<LteCell>, val idle: Boolean)

    class LteChannel(val earfcn: Int, val cells: List<LteCell>)

    /**
     * The serving NR cell (SA). Around a handover the modem fills this TLV in piecemeal: an SM8850
     * briefly reported network 000 000 and TAC 87 on its new cell, i.e. zero network bytes and a TAC of 00 00 57, only
     * the low byte of the real 44375 (0x00AD57); it also once paired the new PCI with the old cell id. So an all-zero
     * network means no network and no TAC ([network], [tac] null), and the round takes both from the system info,
     * which stayed right through those handovers. The LTE cell is read by the same rule.
     */
    class Nr(val network: NasPlmn?, val tac: Int?, val cellId: Long, val pci: Int, val rsrq: Double, val rsrp: Double, val snr: Double)

    /** [ecio] in dB, per QMI's description (not yet seen from a phone on 3G). */
    class WcdmaCell(val uarfcn: Int, val psc: Int, val rscp: Int, val ecio: Int)

    class Wcdma(val network: NasPlmn?, val lac: Int, val cellId: Long, val cell: WcdmaCell, val neighbours: List<WcdmaCell>)

    /**
     * A GSM cell. Neighbours often lack an identity (and then an area), and any cell may lack its BSIC. [rssi] is the
     * upper end of the 1 dB step its RxLev stands for; null at the scale's ends, which mean only "below −110" and
     * "above −48".
     */
    class GsmCell(val network: NasPlmn?, val lac: Int?, val cellId: Long?, val arfcn: Int, val bsic: Int?, val rssi: Double?)

    class Gsm(val cell: GsmCell, val neighbours: List<GsmCell>)

    /** CDMA2000 serving sector from TLV 0x12: SID, NID, Base Station ID and reference PN offset. */
    class Cdma(val sid: Int, val nid: Int, val baseId: Int, val refPn: Int)

    companion object {
        private const val NO_CELL = 0xFFFF_FFFFL
        private const val NO_BSIC = 0xFF

        fun of(reply: QmiReply): NasLocation {
            // Channels above 65535 don't fit the old 16-bit fields; later firmware repeats them in separate 32-bit
            // TLVs, which take precedence.
            val lte = reply.read(0x13) {
                val idle = u8() != 0
                val area = bytes(3)
                val tac = u16().takeUnless { unfilled(area) }
                val cellId = u32()
                val earfcn = u16()
                val pci = u16()
                skip(4) // reselection priority and thresholds
                val cells = list(u8()) { lteCell() }
                end()
                Lte(bcdPlmn(area), tac, cellId, reply.read(0x27) { u32().toInt() } ?: earfcn, pci, cells, idle)
            }
            val elsewhere = reply.read(0x14) {
                skip(1)
                val count = u8()
                val wide = reply.value(0x28)?.let(::QmiValue)
                if (wide != null && wide.u8() != count) throw QmiFormatException("two lists of LTE channels of different length")
                list(count) {
                    val earfcn = u16()
                    skip(3) // reselection thresholds and priority
                    val cells = list(u8()) { lteCell() }
                    LteChannel(wide?.u32()?.toInt() ?: earfcn, cells)
                }.also { end(); wide?.end() }
            }
            val nr = reply.read(0x2F) {
                val area = bytes(3)
                val tac = bigEndian(3).takeUnless { unfilled(area) }
                Nr(bcdPlmn(area), tac, u64(), u16(), rsrq = i16() / 10.0, rsrp = i16() / 10.0, snr = i16() / 10.0).also { end() }
            }
            val wcdma = reply.read(0x11) {
                val cellId = u16().toLong()
                val network = bcdPlmn()
                val lac = u16()
                val serving = wcdmaCell()
                val neighbours = list(u8()) { wcdmaCell() }
                skip(u8() * 6) // GSM cells measured from 3G
                end()
                Wcdma(network, lac, reply.read(0x17) { u32() } ?: cellId, serving, neighbours)
            }
            val gsm = reply.read(0x10) {
                val identity = gsmIdentity()
                skip(4) // timing advance
                val serving = identity(u16())
                val neighbours = list(u8()) { gsmIdentity()(u16()) }
                end()
                Gsm(serving, neighbours)
            }
            val cdma = reply.read(0x12) {
                val sid = u16()
                val nid = u16()
                val baseId = u16()
                val refPn = u16()
                if (left >= 8) skip(8) // base_lat, base_long
                Cdma(sid, nid, baseId, refPn)
            }
            return NasLocation(
                lte = lte, lteElsewhere = elsewhere.orEmpty(),
                lteTimingAdvanceUs = reply.read(0x1E) { i32() }?.takeIf { it != -1 },
                nrArfcn = reply.read(0x2E) { u32() },
                nr = nr, wcdma = wcdma, gsm = gsm, cdma = cdma,
            )
        }

        /** An all-zero network: the modem has not filled in the cell's location yet ([Nr]). */
        private fun unfilled(network: ByteArray): Boolean = network.all { it == 0.toByte() }

        /** PCI, then RSRQ, RSRP and RSSI in tenths, then the cell selection level. */
        private fun QmiValue.lteCell(): LteCell = LteCell(u16(), i16() / 10.0, i16() / 10.0, i16() / 10.0).also { skip(2) }

        /** Channel and scrambling code, then RSCP and Ec/Io. */
        private fun QmiValue.wcdmaCell(): WcdmaCell = WcdmaCell(u16(), u16(), i16(), i16())

        /** A GSM cell's identity; RxLev follows (for the serving cell, after the timing advance). */
        private fun QmiValue.gsmIdentity(): (Int) -> GsmCell {
            val cellId = u32().takeIf { it != NO_CELL }
            val network = bcdPlmn()
            val lac = u16().takeIf { cellId != null }
            val arfcn = u16()
            val bsic = u8().takeIf { it != NO_BSIC }
            return { rxLev -> GsmCell(network, lac, cellId, arfcn, bsic, rssi = if (rxLev in 1..62) rxLev - 110.0 else null) }
        }
    }
}

/** One RF band info entry (0x0031): the band and channel a technology's radio is tuned to. */
class NasRadioBand(
    /** The technology in the service's radio interface numbering ([LTE]). */
    val radio: Int,
    /** The band in the service's band numbering ([nasLteBand]). */
    val band: Int,
    val channel: Long,
    val widthKhz: Int?,
) {
    companion object {
        const val CDMA = 1
        const val EVDO = 2
        const val LTE = 8

        /** Bandwidths in the service's numbering, kHz: LTE's six, then NR's, GSM's 200 kHz, WCDMA's, a late NR one. */
        private val WIDTHS_KHZ = mapOf(
            0 to 1_400, 1 to 3_000, 2 to 5_000, 3 to 10_000, 4 to 15_000, 5 to 20_000,
            6 to 5_000, 7 to 10_000, 8 to 15_000, 9 to 20_000, 10 to 25_000, 11 to 30_000, 12 to 40_000, 13 to 50_000,
            14 to 60_000, 15 to 80_000, 16 to 90_000, 17 to 100_000, 18 to 200_000, 19 to 400_000,
            20 to 200, 22 to 5_000, 23 to 10_000, 24 to 70_000,
        )

        fun of(reply: QmiReply): List<NasRadioBand> {
            // 32-bit channels where the firmware has them, else the old 16-bit list.
            val wide = reply.value(0x11) != null
            val tuned = reply.read(if (wide) 0x11 else 0x01) {
                list(u8()) { Triple(u8(), u16(), if (wide) u32() else u16().toLong()) }.also { end() }
            } ?: return emptyList()
            val widths = reply.read(0x12) { list(u8()) { u8() to i32() }.also { end() }.toMap() }.orEmpty()
            return tuned.map { (radio, band, channel) -> NasRadioBand(radio, band, channel, widths[radio]?.let(WIDTHS_KHZ::get)) }
        }
    }
}

/** Channel list (0x00D2); the round takes only its NR part. */
class NasChannels private constructor(
    /** Serving NR channels; more than one means NR CA. Null if the answer doesn't list them. */
    val nrServing: List<Long>?,
    /** NR RRC state, where the modem has one. */
    val nrState: Int?,
) {
    companion object {
        fun of(reply: QmiReply): NasChannels = NasChannels(
            nrServing = reply.read(0x1C) { list(u8()) { u32() }.also { end() } },
            nrState = reply.read(0x1B) { i32() },
        )
    }
}

/** LTE CA info (0x00AC): the primary carrier and the secondary ones the cell configured. */
class NasAggregation private constructor(val primary: Carrier?, val secondary: List<Carrier>) {
    class Carrier(
        val pci: Int,
        val earfcn: Int,
        /** Band number; null if [nasLteBand] doesn't know it. */
        val band: Int?,
        val widthKhz: Int?,
        /** A secondary carrier the cell configured (active or not); true for the primary. */
        val configured: Boolean = true,
        /** A secondary carrier currently active. */
        val active: Boolean = true,
    )

    companion object {
        /** Secondary carrier states: 0 deconfigured, 1 configured, 2 active. */
        private const val TAKEN_AWAY = 0
        private const val ACTIVE = 2

        /** LTE's six bandwidths in the service's numbering, kHz. */
        private val WIDTHS_KHZ = listOf(1_400, 3_000, 5_000, 10_000, 15_000, 20_000)

        fun of(reply: QmiReply): NasAggregation {
            val primary = reply.read(0x13) {
                val pci = u16()
                val earfcn = u16()
                val width = WIDTHS_KHZ.getOrNull(i32())
                Carrier(pci, reply.read(0x16) { u32().toInt() } ?: earfcn, nasLteBand(u16()), width)
            }
            val secondary = reply.read(0x19) {
                list(u8()) {
                    val pci = u16()
                    val earfcn = u32().toInt()
                    val width = WIDTHS_KHZ.getOrNull(i32())
                    val band = nasLteBand(u16())
                    val state = i32()
                    val index = u8() // sCellIndex-r10 of the RRC configuration
                    skip(1) // whether it has an uplink
                    index to Carrier(pci, earfcn, band, width, configured = state != TAKEN_AWAY, active = state == ACTIVE)
                }.also { end() }
            }
            return NasAggregation(primary, secondary.orEmpty().sortedBy { it.first }.map { it.second })
        }
    }
}

/**
 * LTE bands in the service's numbering from 120 on: not in band number order, since each band got the next free code
 * when modems added it.
 */
private val NAS_LTE_BANDS = intArrayOf(
    1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 17, 33, 34, 35, 36, 37, 38, 39, 40, 18, 19, 20, 21, 24, 25, 41, 42, 43,
    23, 26, 32, 125, 126, 127, 28, 29, 30, 66, 250, 46, 27, 31, 71, 47, 48, 67, 68, 49, 85, 72, 73, 86,
)

/** The LTE band number for a service band code; null if the code is not an LTE band. */
fun nasLteBand(code: Int): Int? = NAS_LTE_BANDS.getOrNull(code - 120)

/** CDMA2000 Band Class (0..19) for a QMI NAS active band code; null if outside CDMA range. */
fun nasCdmaBand(code: Int): Int? = code.takeIf { it in 0..19 }
