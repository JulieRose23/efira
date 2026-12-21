package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import com.efira.app.modem.ordered

/**
 * Turns an iPhone's QMI messages into readings: the hour or so a sysdiagnose's system log keeps when the Baseband
 * logging profile is on (CommCenter logs every QMI packet between iOS and a Qualcomm modem; efira.app/mlog extracts
 * them in the browser). Each is a line `Q <sim> <ms> <QMUX packet in hex>` ([IphoneTrace] reads them).
 *
 * A SIM's cells come from these, second by second:
 * - system info indications (NAS 0x004E, the same values as the 0x004D answer the app reads on Android: [NasSystem];
 *   NR's under other TLV numbers: [appleSystem]): service state, network, TAC and cell;
 * - signal info indications (NAS 0x0051 ≈ 0x004F: [NasSignal]): LTE RSSI, RSRQ, RSRP, SNR; NR RSRP, RSRQ, SNR;
 * - Apple's own NAS message 0x5556 ([AppleCells]): the primary cell's channel and PCI, the other CA carriers, the NR
 *   cell beside LTE or alone (SA), and their bandwidths; what QMI's cell location request gives on Android, which
 *   iOS doesn't send.
 * None of them has neighbours.
 */
object IphoneQmi {
    private const val NAS = 0x03
    /** Media service of iOS's IMS calls; the page sends only codec settings and session ends (view.js mediaCodec). */
    private const val MEDIA = 0x52
    private const val MEDIA_CODEC = 0x0043
    private val MEDIA_ENDS = setOf(0x0042, 0x004C, 0x004F)
    private const val SYSTEM = 0x004E
    private const val SIGNAL = 0x0051
    private const val APPLE_CELLS = 0x5556

    /** One SIM's QMUX packet ([sim] 1 or 2; 0 if the log line named none) at [at] (ms since 1970). */
    class Packet(val sim: Int, val at: Long, val bytes: ByteArray) {
        val service: Int get() = bytes[4].toInt() and 0xFF

        /** The message id, from the service message after the 6-byte QMUX header. */
        val message: Int get() = (bytes[9].toInt() and 0xFF) or ((bytes[10].toInt() and 0xFF) shl 8)
    }

    fun packet(line: String): Packet? {
        val parts = line.split(' ', limit = 4)
        if (parts.size < 4 || parts[0] != "Q") return null
        val bytes = runCatching { hexToBytes(parts[3]) }.getOrNull() ?: return null
        if (bytes.size < 13 || bytes[0].toInt() != 1) return null
        return Packet(parts[1].toIntOrNull() ?: return null, parts[2].toLongOrNull()?.takeIf { it > 0 } ?: return null, bytes)
    }

    /**
     * The service message of [packet] in the form [QmiReply.parse] takes: an indication (flags 4) or answer (2), with a
     * success result added where it has none; an indication carries the same values as the request's answer.
     */
    fun answer(packet: Packet): QmiReply? {
        val sdu = packet.bytes.copyOfRange(6, packet.bytes.size)
        if (sdu.size < 7) return null
        val kind = sdu[0].toInt()
        if (kind != 0x02 && kind != 0x04) return null
        val values = sdu.copyOfRange(7, sdu.size).let {
            if (packet.service == NAS && (packet.message == SYSTEM || packet.message == 0x004D)) appleSystem(it) else it
        }
        val hasOutcome = run {
            var at = 0
            while (at + 3 <= values.size) {
                if (values[at].toInt() == 0x02) return@run true
                at += 3 + ((values[at + 1].toInt() and 0xFF) or ((values[at + 2].toInt() and 0xFF) shl 8))
            }
            false
        }
        val body = if (hasOutcome) values else values + byteArrayOf(0x02, 4, 0, 0, 0, 0, 0)
        val head = byteArrayOf(0x02, sdu[1], sdu[2], sdu[3], sdu[4], body.size.toByte(), (body.size shr 8).toByte())
        return runCatching { QmiReply.parse(head + body) }.getOrNull()
    }

    /** A message's TLVs as (type, bytes) pairs; null if one runs past the end. */
    private fun values(bytes: ByteArray): List<Pair<Int, ByteArray>>? {
        val out = ArrayList<Pair<Int, ByteArray>>()
        var at = 0
        while (at + 3 <= bytes.size) {
            val size = (bytes[at + 1].toInt() and 0xFF) or ((bytes[at + 2].toInt() and 0xFF) shl 8)
            if (at + 3 + size > bytes.size) return null
            out += (bytes[at].toInt() and 0xFF) to bytes.copyOfRange(at + 3, at + 3 + size)
            at += 3 + size
        }
        return out
    }

    /**
     * Apple's system info, with NR's TLVs moved to the numbers [NasSystem] reads. An iPhone with the M25 modem has
     * them two higher, the channel four: service status 0x4C (0x4A), cell 0x4D (0x4B), TAC 0x52 (0x50), PCI 0x56
     * (0x54), identity 0x60 (0x5E), network 0x61 (0x5F), channel 0x64 (0x60); checked in SA and NSA against the
     * modem's trace and Apple's 0x5556. Detected by a 3-byte status 0x4C with 0x4A and 0x4B absent; an Android-style
     * system info passes unchanged.
     */
    internal fun appleSystem(bytes: ByteArray): ByteArray {
        val values = values(bytes) ?: return bytes
        val sizes = values.associate { it.first to it.second.size }
        if (0x4A in sizes || 0x4B in sizes || sizes[0x4C] != 3) return bytes
        val out = java.io.ByteArrayOutputStream(bytes.size)
        for ((type, value) in values) {
            val to = when (type) {
                in 0x4C..0x61 -> type - 2
                0x62, 0x63 -> continue // unknown Apple fields that would be read as the channel
                0x64 -> 0x60
                else -> type
            }
            out.write(to)
            out.write(value.size and 0xFF)
            out.write(value.size shr 8)
            out.write(value)
        }
        return out.toByteArray()
    }

    /**
     * Apple's NAS message 0x5556 (an answer, and an indication as cells change), as seen from the M25 modem in NSA
     * (B3 + B3 + B20 with n1) and SA (n1), checked against iOS's field test mode and the modem's trace:
     * - 0xBB primary LTE cell: [u8 count][u16][u16 MCC][u16 MNC][u8 MNC digits][u16 TAC][u32 cell][u16 EARFCN]
     *   [u16 PCI]…, resource blocks in byte 26 (100: 20 MHz);
     * - 0xBA other carriers: [u8 count], each [u32 EARFCN][u16 PCI][i16 RSRP][i16 RSRQ];
     * - 0xD4 the same carriers with bandwidth: 27 bytes each, [u32 EARFCN][u16 PCI][i16][i16][u32 resource blocks]…;
     * - 0xE1 NR cells: [u8 count], each [u32 ARFCN][u16 PCI][i16 RSRP][i16 RSRQ][i16];
     * - 0xE3 the same with bandwidth: 24 bytes each, bandwidth in Hz at 12 (20 000 000; n78 641760: 90 000 000);
     * - 0xE2 the SA NR cell (E1 and E3 were empty in SA): [u8 count], 41 bytes each, [u16][u16 MCC][u16 MNC]
     *   [u8][u8][u24 TAC][u8][u64 NR cell identity][u32 ARFCN][u16 PCI]…, bandwidth in MHz in byte 34; 0xE0 the same
     *   with a 32-bit identity (37 bytes each: ARFCN at 16, PCI at 20, bandwidth at 30), used where 0xE2 is absent,
     *   without its truncated identity.
     * A level of 0x7FFF or 0x8000 means none. Other iPhones, modems and networks may differ: a value that doesn't fit
     * is left out, never guessed.
     */
    class AppleCells(
        val pcell: Pcell?,
        val scells: List<Carrier>,
        val nr: List<NrCell>,
        /** SA NR cells, primary first. */
        val sa: List<SaCell> = emptyList(),
    ) {
        class Pcell(val mcc: Int, val mnc: Int, val tac: Int, val cellId: Long, val earfcn: Int, val pci: Int, val widthKhz: Int?)
        class Carrier(val earfcn: Int, val pci: Int, val rsrp: Double?, val rsrq: Double?, val widthKhz: Int?)
        class NrCell(val arfcn: Int, val pci: Int, val rsrp: Double?, val rsrq: Double?, val widthKhz: Int?)
        class SaCell(val mcc: Int, val mnc: Int, val tac: Int, val cellId: Long?, val arfcn: Int, val pci: Int, val widthKhz: Int?)

        companion object {
            fun of(reply: QmiReply): AppleCells? {
                if (!reply.ok) return null
                val pcell = reply.value(0xBB)?.takeIf { it.size >= 18 && it[0].toInt() == 1 }?.let { b ->
                    Pcell(b.u16(3), b.u16(5), b.u16(8), b.u32(10), b.u16(14), b.u16(16), if (b.size >= 27) widthOfBlocks(b.u8(26)) else null)
                }
                val widths = HashMap<Pair<Int, Int>, Int>()
                reply.value(0xD4)?.let { b ->
                    val n = if (b.isNotEmpty()) b.u8(0) else 0
                    if (b.size == 1 + n * 27) for (i in 0 until n) {
                        val at = 1 + i * 27
                        widthOfBlocks(b.u32(at + 10).toInt())?.let { widths[b.u32(at).toInt() to b.u16(at + 4)] = it }
                    }
                }
                val scells = reply.value(0xBA)?.let { b ->
                    val n = if (b.isNotEmpty()) b.u8(0) else 0
                    if (b.size != 1 + n * 10) emptyList() else (0 until n).map { i ->
                        val at = 1 + i * 10
                        val earfcn = b.u32(at).toInt()
                        val pci = b.u16(at + 4)
                        Carrier(earfcn, pci, b.level(at + 6, RSRP), b.level(at + 8, RSRQ), widths[earfcn to pci])
                    }
                }.orEmpty()
                val nrWidths = HashMap<Pair<Int, Int>, Int>()
                reply.value(0xE3)?.let { b ->
                    val n = if (b.isNotEmpty()) b.u8(0) else 0
                    if (b.size == 1 + n * 24) for (i in 0 until n) {
                        val at = 1 + i * 24
                        val hz = b.u32(at + 12)
                        if (hz in 1_000_000L..400_000_000L) nrWidths[b.u32(at).toInt() to b.u16(at + 4)] = (hz / 1000).toInt()
                    }
                }
                val nr = reply.value(0xE1)?.let { b ->
                    val n = if (b.isNotEmpty()) b.u8(0) else 0
                    if (b.size != 1 + n * 12) emptyList() else (0 until n).map { i ->
                        val at = 1 + i * 12
                        val arfcn = b.u32(at).toInt()
                        val pci = b.u16(at + 4)
                        NrCell(arfcn, pci, b.level(at + 6, RSRP), b.level(at + 8, RSRQ), nrWidths[arfcn to pci])
                    }
                }.orEmpty()
                val sa = saCells(reply.value(0xE2), 41, long = true) ?: saCells(reply.value(0xE0), 37, long = false).orEmpty()
                if (pcell == null && scells.isEmpty() && nr.isEmpty() && sa.isEmpty()) return null
                return AppleCells(pcell, scells, nr, sa)
            }

            /**
             * 0xE2 ([size] 41, 64-bit identity) or 0xE0 (37, identity truncated to 32 bits: dropped); null if it
             * doesn't fit.
             */
            private fun saCells(b: ByteArray?, size: Int, long: Boolean): List<SaCell>? {
                if (b == null || b.isEmpty()) return null
                val n = b.u8(0)
                if (n == 0 || b.size != 1 + n * size) return null
                val shift = if (long) 4 else 0
                return (0 until n).map { i ->
                    val at = 1 + i * size
                    SaCell(
                        mcc = b.u16(at + 2), mnc = b.u16(at + 4), tac = b.u16(at + 8) or (b.u8(at + 10) shl 16),
                        cellId = if (long) b.u32(at + 12) or (b.u32(at + 16) shl 32) else null,
                        arfcn = b.u32(at + 16 + shift).toInt(), pci = b.u16(at + 20 + shift),
                        widthKhz = b.u8(at + 30 + shift).takeIf { it in NR_WIDTHS_MHZ }?.let { it * 1000 },
                    )
                }
            }

            private val NR_WIDTHS_MHZ = setOf(5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100, 200, 400)

            private fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF
            private fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
            private fun ByteArray.u32(at: Int): Long = (u16(at).toLong()) or (u16(at + 2).toLong() shl 16)

            /**
             * A level in whole dB within [range]: null for 0x7FFF, 0x8000, and 0, which the message gives an unmeasured
             * carrier (a B3 SCell read 0 for one second between −103 and −104).
             */
            private fun ByteArray.level(at: Int, range: IntRange): Double? {
                val v = u16(at).let { if (it >= 0x8000) it - 0x10000 else it }
                return v.takeIf { it != 0 && it in range }?.toDouble()
            }

            private val RSRP = -160..-30
            private val RSRQ = -45..10

            /** LTE bandwidth from its resource block count. */
            private fun widthOfBlocks(blocks: Int): Int? = when (blocks) {
                6 -> 1_400
                15 -> 3_000
                25 -> 5_000
                50 -> 10_000
                75 -> 15_000
                100 -> 20_000
                else -> null
            }
        }
    }

    /** What is known of one SIM at a moment: the latest of each message. */
    private class SimState {
        var system: NasSystem? = null
        var signal: NasSignal? = null
        var cells: AppleCells? = null
        /** The call's codec while iOS's media session is active ("AMR-WB 12.65"); null between calls. */
        var codec: String? = null
    }

    /**
     * The codec from a media settings request (0x0043): TLV 0x14 is [u32 codec][u32 mode]. With the M25 modem
     * (VoLTE), codec 1 mode 2 is what iOS's log calls "AMR-WB, Codec Mode 2" and the modem's trace "AMR-WB 12.65".
     * Other codecs (AMR, EVS) were never seen: "Codec <n>" until they are.
     */
    internal fun codecOf(bytes: ByteArray): String? {
        if (bytes.size < 13) return null
        val value = values(bytes.copyOfRange(13, bytes.size))?.firstOrNull { it.first == 0x14 }?.second ?: return null
        if (value.size < 8) return null
        fun u32(at: Int) = (0 until 4).fold(0L) { v, i -> v or ((value[at + i].toLong() and 0xFF) shl (8 * i)) }
        val codec = u32(0).toInt()
        val mode = u32(4).toInt()
        return when (codec) {
            1 -> AMR_WB_KBPS.getOrNull(mode)?.let { "AMR-WB $it" } ?: "AMR-WB"
            else -> "Codec $codec"
        }
    }

    /** Modem statistics holding only a call's codec, both directions (no carrier: the cells are the reading's own). */
    internal fun speechStats(codec: String): org.json.JSONObject =
        org.json.JSONObject().put("carriers", org.json.JSONArray()).put("speech", org.json.JSONArray().put(codec).put(codec))

    /** AMR-WB rates by mode (3GPP TS 26.201), as the modem's trace names a call's codec. */
    private val AMR_WB_KBPS = listOf("6.60", "8.85", "12.65", "14.25", "15.85", "18.25", "19.85", "23.05", "23.85")

    /**
     * [packets] (time order) with a SIM assigned to each whose log line named none ([Packet.sim] 0).
     *
     * CommCenter writes `Sim=n` only for QMUX clients iOS bound to a subscription. On an iPhone with the M25 modem
     * (one eSIM), 256 of an hour's 2992 NAS packets had no SIM, all from one client (0x13): signal indications (0x0051)
     * and Apple's 0x5568. The signal indications belong to the eSIM (in 182 of 192 the RSRP is SIM 1's latest), and
     * dropping them lost 39 of 509 readings. A client bound to no subscription is served on the modem's primary one,
     * which iOS calls SIM 1.
     *
     * In order: a packet naming its SIM keeps it and records it for its client (service and QMUX client); one naming
     * none takes its client's last SIM; one whose client never named one takes the only SIM seen so far, else SIM 1.
     */
    fun withSims(packets: List<Packet>): List<Packet> {
        if (packets.none { it.sim == 0 }) return packets
        val clients = HashMap<Int, Int>()
        val named = LinkedHashSet<Int>()
        return packets.map { packet ->
            val client = (packet.service shl 8) or (packet.bytes[5].toInt() and 0xFF)
            if (packet.sim != 0) {
                clients[client] = packet.sim
                named += packet.sim
                packet
            } else {
                Packet(clients[client] ?: named.singleOrNull() ?: 1, packet.at, packet.bytes)
            }
        }
    }

    /**
     * Readings from [packets] (time order): one at the end of each second with a NAS message, for every SIM that has
     * system info by then. [keep] selects the wanted moments (the modem's own trace is better where present). Packets
     * without a SIM get one first ([withSims]).
     */
    fun readings(packets: List<Packet>, keep: (Long) -> Boolean = { true }): List<Pair<Long, List<SimRadio>>> {
        val sims = sortedMapOf<Int, SimState>()
        val out = ArrayList<Pair<Long, List<SimRadio>>>()
        var pendingSecond = -1L
        fun emit() {
            if (pendingSecond < 0) return
            val at = pendingSecond * 1000 + 999
            pendingSecond = -1
            if (!keep(at)) return
            val radios = sims.mapNotNull { (sim, state) -> radio(sim - 1, state) }
            if (radios.isNotEmpty()) out += at to radios
        }
        for (packet in withSims(packets)) {
            if (packet.sim !in 1..2) continue
            if (packet.service == MEDIA) {
                val second = Math.floorDiv(packet.at, 1000L)
                if (pendingSecond >= 0 && second != pendingSecond) emit()
                val state = sims.getOrPut(packet.sim) { SimState() }
                when (packet.message) {
                    MEDIA_CODEC -> state.codec = codecOf(packet.bytes) ?: continue
                    in MEDIA_ENDS -> state.codec = null
                    else -> continue
                }
                pendingSecond = second
                continue
            }
            if (packet.service != NAS) continue
            val second = Math.floorDiv(packet.at, 1000L)
            if (pendingSecond >= 0 && second != pendingSecond) emit()
            val reply = answer(packet) ?: continue
            val state = sims.getOrPut(packet.sim) { SimState() }
            when (packet.message) {
                SYSTEM, 0x004D -> state.system = runCatching { NasSystem.of(reply) }.getOrNull() ?: continue
                SIGNAL, 0x004F -> state.signal = runCatching { NasSignal.of(reply) }.getOrNull() ?: continue
                APPLE_CELLS -> state.cells = AppleCells.of(reply) ?: continue
                else -> continue
            }
            pendingSecond = second
        }
        emit()
        return out
    }

    /**
     * Keeps only levels that are measurements: a technology's set is dropped where its RSRP isn't one. Returning to a
     * cell the modem reports zeros (RSRP 0, RSRQ 0, RSSI −125, SNR −18.4 in one indication).
     */
    private fun NasSignal.measured(): NasSignal {
        val lte = lteRsrp != null && lteRsrp in -160..-30
        val nr = nrRsrp != null && nrRsrp in -160..-30
        if ((lte || lteRsrp == null) && (nr || nrRsrp == null)) return this
        return NasSignal.of(this, lte, nr)
    }

    /** One SIM's cells from its state; null without system info, or with neither service nor a cell. */
    private fun radio(slot: Int, state: SimState): SimRadio? {
        val system = state.system ?: return null
        val signal = state.signal?.measured()
        val apple = state.cells
        val cells = ArrayList<RadioCell>()
        val lteCamp = system.camp(Rat.LTE)
        val onLte = system.inService(Rat.LTE) || system.limited(Rat.LTE)
        val onNr = system.inService(Rat.NR) || system.limited(Rat.NR)
        if (onLte) {
            // Apple's primary cell, only if it is the one the system info names (not a stale one).
            val pcell = apple?.pcell?.takeIf { lteCamp?.cellId == null || it.cellId == lteCamp.cellId }
            // The message lacks the MNC length: 2 digits below 100 (the system info names the network anyway).
            val network = lteCamp?.network ?: pcell?.let { NasPlmn("%03d".format(it.mcc), if (it.mnc >= 100) "%03d".format(it.mnc) else "%02d".format(it.mnc)) }
            cells += RadioCell(
                rat = Rat.LTE, role = CellRole.PRIMARY, mcc = network?.mcc, mnc = network?.mnc,
                tac = lteCamp?.tac ?: pcell?.tac, cellId = lteCamp?.cellId ?: pcell?.cellId,
                pci = pcell?.pci, arfcn = pcell?.earfcn, band = pcell?.earfcn?.let(::lteBandForEarfcn), bandwidthKhz = pcell?.widthKhz,
                rsrp = signal?.lteRsrp?.toDouble(), rsrq = signal?.lteRsrq?.toDouble(), rssi = signal?.lteRssi?.toDouble(), sinr = signal?.lteSnr,
            )
            if (pcell != null) for (carrier in apple.scells) {
                cells += RadioCell(
                    rat = Rat.LTE, role = CellRole.SECONDARY, pci = carrier.pci, arfcn = carrier.earfcn, band = lteBandForEarfcn(carrier.earfcn),
                    bandwidthKhz = carrier.widthKhz, rsrp = carrier.rsrp, rsrq = carrier.rsrq,
                )
            }
        }
        // NSA NR only while measured (NR levels in the signal info), as on Android.
        val nrMeasured = signal?.nrRsrp != null || signal?.nrRsrq != null
        if (onLte && nrMeasured) {
            for ((index, cell) in apple?.nr.orEmpty().withIndex()) {
                val first = index == 0
                cells += RadioCell(
                    rat = Rat.NR, role = CellRole.SECONDARY,
                    pci = cell.pci, arfcn = cell.arfcn, band = soleNrBand(cell.arfcn.toLong()), bandwidthKhz = cell.widthKhz,
                    rsrp = (if (first) signal?.nrRsrp?.toDouble() else null) ?: cell.rsrp,
                    rsrq = (if (first) signal?.nrRsrq?.toDouble() else null) ?: cell.rsrq,
                    sinr = if (first) signal?.nrSnr else null,
                )
            }
        }
        // SA when in service on NR: the cell the system info names, with Apple's channel and bandwidth if it is the
        // same cell (not a stale one); then the message's other NR cells.
        if (!onLte && onNr) {
            val sa = apple?.sa?.firstOrNull()?.takeIf { system.nrPci == null || it.pci == system.nrPci }
            val arfcn = system.nrArfcn?.toInt()?.takeIf { it > 0 } ?: sa?.arfcn
            val pci = system.nrPci ?: sa?.pci
            val network = system.camp(Rat.NR)?.network ?: system.network
                ?: sa?.let { NasPlmn("%03d".format(it.mcc), if (it.mnc >= 100) "%03d".format(it.mnc) else "%02d".format(it.mnc)) }
            if (arfcn != null || pci != null) cells += RadioCell(
                rat = Rat.NR, role = CellRole.PRIMARY, mcc = network?.mcc, mnc = network?.mnc,
                tac = system.nrTac ?: sa?.tac, cellId = system.nrCellId ?: sa?.cellId,
                pci = pci, arfcn = arfcn, band = arfcn?.let { soleNrBand(it.toLong()) },
                bandwidthKhz = sa?.widthKhz?.takeIf { sa.arfcn == arfcn },
                rsrp = signal?.nrRsrp?.toDouble(), rsrq = signal?.nrRsrq?.toDouble(), sinr = signal?.nrSnr,
            )
            if (sa != null) {
                for (cell in apple.sa.drop(1)) cells += RadioCell(
                    rat = Rat.NR, role = CellRole.SECONDARY, pci = cell.pci, arfcn = cell.arfcn,
                    band = soleNrBand(cell.arfcn.toLong()), bandwidthKhz = cell.widthKhz,
                )
                for (cell in apple.nr) cells += RadioCell(
                    rat = Rat.NR, role = CellRole.SECONDARY, pci = cell.pci, arfcn = cell.arfcn,
                    band = soleNrBand(cell.arfcn.toLong()), bandwidthKhz = cell.widthKhz,
                    rsrp = cell.rsrp, rsrq = cell.rsrq,
                )
            }
        }
        if (cells.isEmpty()) return null
        val mode = when {
            onLte && cells.any { it.rat == Rat.NR } -> NetworkMode.NR_NSA
            onLte && cells.any { it.role == CellRole.SECONDARY } -> NetworkMode.LTE_CA
            onLte -> NetworkMode.LTE
            else -> NetworkMode.NR_SA
        }
        // The call's codec in the form modem statistics carry it (DiagStats.speech, both directions).
        val diag = state.codec?.let { codec -> DiagStats.parse(speechStats(codec)) }
        return SimRadio(slot + 1, slot, "", mode, cells.ordered(), diag = diag, limited = !system.inService(Rat.LTE) && !system.inService(Rat.NR))
    }
}
