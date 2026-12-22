package com.efira.app.modem.qc

import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.NrMode
import com.efira.app.modem.PlmnLock
import com.efira.app.modem.Rat
import com.efira.app.modem.UsageSetting

/*
 * Forcing on a Qualcomm modem: the QMI requests that restrict it and the readers of its replies. Everything goes to the
 * network access service (NAS) except the hardware band list, which the device management service (DMS) holds. The
 * helper (modemd/efira-qmid.c) only relays the messages.
 */

object QmiService {
    const val DMS = 0x02
    const val NAS = 0x03
    const val UIM = 0x0B
    const val SAR = 0x11
    const val IMSA = 0x21
    const val PDC = 0x24
}

/** QMI error: the request changes nothing (already in effect). */
internal const val QMI_NO_EFFECT = 26

/** QMI error: refused in the current state (older modems; a cell lock with the radio on, see [QmiControl]). */
internal const val QMI_INCOMPATIBLE_STATE = 90

/** QMI error: a value the modem never takes, e.g. the X52 (Snapdragon 750G) given a single NR list. */
internal const val QMI_MISSING_ARGUMENT = 17

/**
 * QMI errors that refuse the request itself rather than the moment, so the same bytes are refused again: 1 malformed,
 * 17 missing argument ([QMI_MISSING_ARGUMENT]), 25 device unsupported, 48 invalid argument, 58 encoding (a value whose
 * length or form the modem's definition does not have), 71 unknown message, 94 not supported.
 */
internal val QMI_REFUSED_FOR_GOOD = setOf(1, 17, 25, 48, 58, 71, 94)

/** The modem's operating mode (DMS): online, or low power (all SIM radios off, as in airplane mode). Modem-wide. */
internal object QmiModemMode {
    const val ONLINE = 0
    const val LOW_POWER = 1

    val READ = QmiRequest(0x002D)

    fun set(mode: Int): QmiRequest = qmiRequest(0x002E) { value(0x01) { u8(mode) } }

    fun of(reply: QmiReply): Int? = if (reply.ok) reply.read(0x01) { u8() } else null
}

/** A message's values, by type. */
private fun valuesOf(from: QmiValue): Map<Int, ByteArray> {
    val out = LinkedHashMap<Int, ByteArray>()
    while (from.left > 0) {
        val type = from.u8()
        out[type] = from.bytes(from.u16())
    }
    return out
}

/** Band bitmask as the modem stores LTE and NR bands: band 1 is the lowest bit of the first byte. */
internal fun bandBits(bands: Iterable<Int>, bytes: Int): ByteArray {
    val bits = ByteArray(bytes)
    for (band in bands) {
        require(band in 1..bytes * 8) { "band $band does not fit $bytes bytes" }
        bits[(band - 1) / 8] = (bits[(band - 1) / 8].toInt() or (1 shl ((band - 1) % 8))).toByte()
    }
    return bits
}

internal fun bandsOf(bits: ByteArray): Set<Int> =
    (1..bits.size * 8).filterTo(LinkedHashSet()) { band -> (bits[(band - 1) / 8].toInt() shr ((band - 1) % 8)) and 1 == 1 }

/**
 * GSM, WCDMA and CDMA bands share one 64-bit word, one bit per band in no particular order: the bit layout of the DMS
 * band capability and the NAS band preference. GSM 900 has two bits (extended and primary), always set together.
 */
internal object LegacyBands {
    private val GSM = mapOf(850 to (1L shl 19), 900 to ((1L shl 8) or (1L shl 9)), 1800 to (1L shl 7), 1900 to (1L shl 21))
    private val WCDMA = mapOf(
        1 to (1L shl 22), 2 to (1L shl 23), 3 to (1L shl 24), 4 to (1L shl 25), 5 to (1L shl 26), 6 to (1L shl 27),
        7 to (1L shl 48), 8 to (1L shl 49), 9 to (1L shl 50), 19 to (1L shl 60), 11 to (1L shl 61),
    )
    /** CDMA band classes; BC0 has two bits (A and B system), always set together. */
    private val CDMA = mapOf(
        0 to ((1L shl 0) or (1L shl 1)), 1 to (1L shl 2), 2 to (1L shl 3), 3 to (1L shl 4), 4 to (1L shl 5),
        5 to (1L shl 6), 6 to (1L shl 10), 7 to (1L shl 11), 8 to (1L shl 12), 9 to (1L shl 13), 10 to (1L shl 14),
        11 to (1L shl 15), 12 to (1L shl 28), 14 to (1L shl 29), 15 to (1L shl 31), 16 to (1L shl 56),
        17 to (1L shl 57), 18 to (1L shl 58), 19 to (1L shl 59),
    )

    private fun table(family: BandFamily) = when (family) {
        BandFamily.GSM -> GSM
        BandFamily.CDMA -> CDMA
        else -> WCDMA
    }

    fun bands(family: BandFamily, word: Long): Set<Int> = table(family).filterValues { word and it != 0L }.keys.sorted().toCollection(LinkedHashSet())

    /** [word] with the family's bands replaced by [bands]; null if a band has no bit. */
    fun with(family: BandFamily, word: Long, bands: Set<Int>): Long? {
        val places = table(family)
        if (!places.keys.containsAll(bands)) return null
        val all = places.values.fold(0L) { bits, bit -> bits or bit }
        return (word and all.inv()) or bands.fold(0L) { bits, band -> bits or places.getValue(band) }
    }
}

/** Bands the modem hardware supports (DMS 0x0045); [legacy] is the GSM/WCDMA/CDMA word. */
class QmiHardware(val legacy: Long, val lte: Set<Int>, val nr: Set<Int>) {
    val gsm: Set<Int> get() = LegacyBands.bands(BandFamily.GSM, legacy)
    val wcdma: Set<Int> get() = LegacyBands.bands(BandFamily.WCDMA, legacy)
    val cdma: Set<Int> get() = LegacyBands.bands(BandFamily.CDMA, legacy)

    fun bands(family: BandFamily): Set<Int> = when (family) {
        BandFamily.LTE -> lte
        BandFamily.NR, BandFamily.NR_NSA, BandFamily.NR_SA -> nr
        BandFamily.WCDMA -> wcdma
        BandFamily.GSM -> gsm
        BandFamily.CDMA -> cdma
    }

    companion object {
        val REQUEST = QmiRequest(0x0045)

        /** LTE comes as a word for bands 1–64 plus a list that goes past 64; both count. NR is a list. */
        fun of(reply: QmiReply): QmiHardware? {
            if (!reply.ok) return null
            fun numbers(type: Int): Set<Int> = reply.read(type) { list(u16()) { u16() } }.orEmpty().filter { it > 0 }.sorted().toCollection(LinkedHashSet())
            val low = reply.read(0x10) { bandsOf(bytes(8)) }.orEmpty()
            return QmiHardware(reply.read(0x01) { u64() } ?: 0L, (low + numbers(0x12)).sorted().toCollection(LinkedHashSet()), numbers(0x13))
        }
    }
}

/** A SIM's system selection preference (NAS 0x0034): allowed technologies, bands and network. */
class QmiSelection(
    /** Technologies as the service's bits ([TECHNOLOGIES]); null if the reply omits them. */
    val technologyBits: Int?,
    val legacy: Long?,
    val lte: Set<Int>?,
    val nrSa: Set<Int>?,
    val nrNsa: Set<Int>?,
    val nrMode: NrMode?,
    /** The network held by manual selection; not manual under automatic selection. */
    val network: PlmnLock,
    /** Usage setting (voice or data centric); null if not reported or neither. */
    val usage: UsageSetting? = null,
) {
    val technologies: Set<Rat> get() = TECHNOLOGIES.filterValues { (technologyBits ?: 0) and it != 0 }.keys

    companion object {
        val REQUEST = QmiRequest(0x0034)

        val TECHNOLOGIES = linkedMapOf(
            Rat.CDMA to 0x01, Rat.EVDO to 0x02, Rat.GSM to 0x04, Rat.WCDMA to 0x08,
            Rat.LTE to 0x10, Rat.NR to 0x40,
        )
        private const val MANUAL = 1

        /**
         * LTE bands are in a 256-bit value, or in the older 64-bit one on modems without it. The NR mode is a 4-byte
         * value whose first byte holds it. Network selection comes as a mode byte plus, separately, the manual PLMN
         * with a 3-digit-MNC flag. A modem that reports manual without a network has lost it (radio restart) and holds
         * none.
         */
        fun of(reply: QmiReply): QmiSelection? {
            if (!reply.ok) return null
            val kind = reply.read(0x16) { u8() }
            val held = reply.read(0x1B) {
                val mcc = u16()
                val mnc = u16()
                PlmnLock(true, mcc, mnc, if (flag() || mnc > 99) 3 else 2)
            }
            return QmiSelection(
                technologyBits = reply.read(0x11) { u16() },
                legacy = reply.read(0x12) { u64() },
                lte = reply.read(0x23) { bandsOf(bytes(32)) } ?: reply.read(0x15) { bandsOf(bytes(8)) },
                nrSa = reply.read(0x2C) { bandsOf(bytes(64)) },
                nrNsa = reply.read(0x2D) { bandsOf(bytes(64)) },
                nrMode = reply.read(0x2B) { u8().also { skip(3); end() } }?.let(MODES::get),
                network = held?.takeIf { kind == null || kind == MANUAL } ?: PlmnLock(false, 0, 0),
                usage = reply.read(0x1F) { u32().toInt() }?.let { told -> USAGES.entries.firstOrNull { it.value == told }?.key },
            )
        }

        internal val MODES = mapOf(0 to NrMode.BOTH, 1 to NrMode.NSA, 2 to NrMode.SA)
        internal val USAGES = mapOf(UsageSetting.VOICE to 1, UsageSetting.DATA to 2)
    }
}

/** NR cell lock as the modem reports it (NAS 0x010F). */
class QmiNrLock(
    /** The locked cell or channels, of the kinds the app sets; empty for no lock or another kind. */
    val cells: List<CellLock>,
    /** A lock of a kind the app doesn't set, in a word; null otherwise. */
    val other: String?,
    val none: Boolean,
) {
    companion object {
        val REQUEST = QmiRequest(0x010F)

        private const val CELL = 0
        private const val CHANNELS = 1
        private const val NONE = 2
        private const val SEVERAL = 3
        private const val STATIONS = 4

        /**
         * Lock kind, then its contents in a separate TLV: a cell as PCI, SCS, channel and bands; channels as a counted
         * list of channel and SCS.
         */
        fun of(reply: QmiReply): QmiNrLock? {
            if (!reply.ok) return null
            return when (reply.read(0x10) { u32().toInt() }) {
                CELL -> QmiNrLock(listOfNotNull(reply.read(0x11) { u16().let { pci -> skip(4); CellLock(u32().toInt(), pci) } }), null, false)
                CHANNELS -> QmiNrLock(reply.read(0x12) { list(u8()) { CellLock(u32().toInt(), -1).also { skip(4) } } }.orEmpty(), null, false)
                NONE -> QmiNrLock(emptyList(), null, true)
                SEVERAL -> QmiNrLock(emptyList(), "several cells", false)
                STATIONS -> QmiNrLock(emptyList(), "gNodeBs", false)
                // Unknown or missing kind: no lock to show, but not known to be absent either.
                else -> QmiNrLock(emptyList(), null, false)
            }
        }
    }
}

/**
 * Whether the modem accepts separate NSA and SA band lists, from its replies when each list was written back unchanged
 * (true accepted, false refused, null no reply).
 */
class QmiNrLists(
    val sa: Boolean?, val nsa: Boolean?,
    /** Whether the modem takes an NR mode, asked the same way (an X52 refuses even its own back); null: not known. */
    val mode: Boolean? = null,
) {
    /** Known only when both replied; separate only when both were accepted. */
    val separate: Boolean? get() = if (sa == null || nsa == null) null else sa && nsa
}

/** Everything the modem holds a SIM to, read in one pass. */
class QmiHeld(
    val selection: QmiSelection?,
    val hardware: QmiHardware?,
    /** Locked LTE cells; null if the modem doesn't answer that request. */
    val lteCells: List<CellLock>?,
    val nrLock: QmiNrLock?,
    val nrLists: QmiNrLists?,
    /** Why [selection] is missing, if it is. */
    val failure: String? = null,
) {
    /** The modem has NR and hasn't been probed yet for separate band lists (the first read probes). */
    val unprobed: Boolean get() = nrLists == null && !hardware?.nr.isNullOrEmpty()

    /**
     * The [Forcing] state; null when the selection couldn't be read. [setMode] is the NR mode the app set on this SIM
     * and the modem still holds. NSA counts as forced only then, since a phone may keep a SIM on NSA by itself (dual
     * SIM with SA on the other one, an operator without SA). SA alone is never a default and always counts.
     */
    fun forcing(setMode: NrMode? = null): Forcing? {
        val selection = selection ?: return null
        val mode = selection.nrMode ?: NrMode.BOTH
        val word = selection.legacy ?: 0L
        // GSM/WCDMA: only bands the hardware has; the word names every band the firmware knows.
        val shown = if (hardware != null) word and hardware.legacy else word
        val lists = mapOf(
            BandFamily.LTE to selection.lte.orEmpty(),
            BandFamily.NR_NSA to selection.nrNsa.orEmpty(),
            BandFamily.NR_SA to selection.nrSa.orEmpty(),
            BandFamily.WCDMA to LegacyBands.bands(BandFamily.WCDMA, shown),
            BandFamily.GSM to LegacyBands.bands(BandFamily.GSM, shown),
            BandFamily.CDMA to LegacyBands.bands(BandFamily.CDMA, shown),
        )
        return Forcing(
            technologies = selection.technologies,
            // The single NR list is where the two reported lists agree (one write sets both).
            bands = lists + (BandFamily.NR to (selection.nrSa.orEmpty() intersect selection.nrNsa.orEmpty())),
            nrMode = mode,
            nrModeForced = mode == NrMode.SA || mode != NrMode.BOTH && mode == setMode,
            hardware = BandFamily.entries.associateWith { hardware?.bands(it).orEmpty() },
            lteCells = lteCells,
            nrCell = nrLock?.other,
            // A modem with NR that answers the lock query supports a lock.
            nrCells = nrLock?.cells?.takeIf { !hardware?.nr.isNullOrEmpty() },
            nrLockSa = false,
            nrSeparate = nrLists?.separate,
            nrModeSettable = nrLists?.mode != false,
            plmn = selection.network,
            usage = selection.usage,
        )
    }
}

object QmiForcing {
    /** Most cells of one channel in an LTE lock. */
    const val MAX_CELLS = 6

    /** Binds a client to SIM 1 or 2; every client starts bound to SIM 1. */
    fun bind(sim: Int): QmiRequest = qmiRequest(0x0045) { value(0x01) { u8(sim - 1) } }

    val LTE_CELLS = QmiRequest(0x00D7)

    /** Cells of an LTE lock: a counted list of PCI and channel. The channel is 16 bits here whatever was set. */
    fun lteCells(reply: QmiReply): List<CellLock>? {
        if (!reply.ok) return null
        return reply.read(0x10) { list(u8()) { u16().let { pci -> CellLock(u16(), pci) } } }.orEmpty()
    }

    /** A selection preference change, marked permanent (TLV 0x17). */
    private inline fun preference(write: QmiValues.() -> Unit): QmiRequest = qmiRequest(0x0033) {
        value(0x17) { u8(1) }
        write()
    }

    fun technologies(set: Set<Rat>): QmiRequest =
        preference { value(0x11) { u16(set.fold(0) { bits, rat -> bits or QmiSelection.TECHNOLOGIES.getValue(rat) }) } }

    /** LTE bands: in the old 64-bit value when all fit, else in the 256-bit one. Never both: modems refuse that. */
    fun lteBands(bands: Set<Int>): QmiRequest =
        if (bands.all { it <= 64 }) preference { raw(0x15, bandBits(bands, 8)) } else preference { raw(0x24, bandBits(bands, 32)) }

    /**
     * NR bands: one list for both NR modes, or the list of one. The modem reports the two lists under other TLVs
     * (0x2C, 0x2D) than it takes them under.
     */
    fun nrBands(family: BandFamily, bands: Set<Int>): QmiRequest = preference {
        raw(
            when (family) {
                BandFamily.NR_SA -> 0x2F
                BandFamily.NR_NSA -> 0x30
                else -> 0x2B
            },
            bandBits(bands, 64),
        )
    }

    fun legacyBands(word: Long): QmiRequest = preference { value(0x12) { u64(word) } }

    fun mode(mode: NrMode): QmiRequest = preference { value(0x2E) { u32(QmiSelection.MODES.entries.first { it.value == mode }.key.toLong()) } }

    /** Usage setting; reported under TLV 0x1F but set under 0x21. */
    fun usage(usage: UsageSetting): QmiRequest = preference { value(0x21) { u32(QmiSelection.USAGES.getValue(usage).toLong()) } }

    /**
     * The network to stay on, or null for automatic selection. A 3-digit MNC starting with 0 needs its own TLV to be
     * told from the 2-digit one; other codes read the same either way.
     */
    fun network(lock: ForcingCommand.LockPlmn?): QmiRequest = preference {
        value(0x16) {
            u8(if (lock == null) 0 else 1)
            u16(lock?.mcc ?: 0)
            u16(lock?.mnc ?: 0)
        }
        if (lock != null && lock.mncDigits == 3 && lock.mnc < 100) value(0x1A) { u8(1) }
    }

    /** Locks to these cells of one LTE channel; an empty list releases. */
    fun lteLock(earfcn: Int, pcis: List<Int>): QmiRequest = qmiRequest(0x00D8) {
        value(0x01) {
            u8(pcis.size)
            for (pci in pcis) {
                u16(pci)
                u32(earfcn.toLong())
            }
        }
        value(0x10) { u8(1) }
    }

    private val SPACINGS = listOf(15, 30, 60, 120, 240)

    private fun spacing(khz: Int): Long = SPACINGS.indexOf(khz).also { require(it >= 0) { "no subcarrier spacing of $khz kHz" } }.toLong()

    /** Locks to one NR cell: PCI, SSB subcarrier spacing and channel, and the band as a single set bit. */
    fun nrCellLock(arfcn: Long, pci: Int, scsKhz: Int, band: Int): QmiRequest = qmiRequest(0x010E) {
        value(0x01) { u32(0) }
        value(0x10) {
            u16(pci)
            u32(spacing(scsKhz))
            u32(arfcn)
            bytes(bandBits(listOf(band), 64))
        }
    }

    fun nrChannelLock(arfcn: Long, scsKhz: Int): QmiRequest = qmiRequest(0x010E) {
        value(0x01) { u32(1) }
        value(0x11) {
            u8(1)
            u32(arfcn)
            u32(spacing(scsKhz))
        }
    }

    /** Releases an NR lock. Most firmware refuses this when there is no lock, so send it only when there is one. */
    val NR_RELEASE: QmiRequest = qmiRequest(0x010E) { value(0x01) { u32(2) } }

    /**
     * Bars a GSM cell, or ends its bar. The modem compares the whole identity (seen on an X52: a request without the
     * cell ID, or with another one, bars nothing), leaves the cell at once if it is on it and skips it in later
     * searches, through a radio restart and a stay on LTE, until the time runs out or the modem restarts. A new bar of
     * the same cell replaces the old one, so [bar] false gives it the shortest time.
     */
    fun barGsm(cell: com.efira.app.modem.GsmCellId, bar: Boolean): QmiRequest = qmiRequest(0x00BE) {
        value(0x01) {
            u16(cell.arfcn)
            u8(cell.bsic)
            bytes(plmnOctets(cell.mcc, cell.mnc, cell.mncDigits))
            u16(cell.cid)
            u16(cell.lac)
        }
        value(0x02) { u32(if (bar) BAR_LONGEST else BAR_OVER) }
    }

    /**
     * The bar's time. An X52 takes it as milliseconds (25 000 ended after 25 s), though the interface describes
     * minutes. This value stays long, and positive as a signed number, either way: 22 days as milliseconds, 19 as
     * minutes turned into milliseconds in 32 bits.
     */
    const val BAR_LONGEST = 0x71000000L
    const val BAR_OVER = 1L

    /** A PLMN as TS 24.008 10.5.1.3 packs it: MCC and MNC digits in half octets, 0xF for a missing third MNC digit. */
    internal fun plmnOctets(mcc: Int, mnc: Int, mncDigits: Int): ByteArray {
        val c = "%03d".format(mcc).map { it - '0' }
        val n = mnc.toString().padStart(mncDigits, '0').map { it - '0' }
        return byteArrayOf((c[1] shl 4 or c[0]).toByte(), ((n.getOrNull(2) ?: 0xF) shl 4 or c[2]).toByte(), (n[1] shl 4 or n[0]).toByte())
    }

    /**
     * A request's short name for the app's log and errors. A selection preference change is named by its first value
     * other than the duration (0x17); the builders above write one each.
     */
    fun name(request: QmiRequest): String = when (request.message) {
        0x00D8 -> "LTE cell lock"
        0x010E -> "NR cell lock"
        0x00BE -> "GSM cell block"
        0x0033 -> when (firstValue(request.values, skip = 0x17)) {
            0x11 -> "Network type"
            0x12 -> "GSM/WCDMA bands"
            0x15, 0x24 -> "LTE bands"
            0x2B -> "NR bands"
            0x2F -> "NR SA bands"
            0x30 -> "NR NSA bands"
            0x2E -> "NR mode"
            0x16 -> "PLMN lock"
            0x21 -> "Usage setting"
            else -> "Selection preference"
        }
        else -> "NAS 0x%04X".format(request.message)
    }

    /** The type of the first value in [values] (type byte, 16-bit length, bytes) other than [skip]; null if none. */
    private fun firstValue(values: ByteArray, skip: Int): Int? {
        var at = 0
        while (at + 3 <= values.size) {
            val type = values[at].toInt() and 0xFF
            if (type != skip) return type
            at += 3 + ((values[at + 1].toInt() and 0xFF) or ((values[at + 2].toInt() and 0xFF) shl 8))
        }
        return null
    }

    /**
     * Whether [held] shows what [request] asked for. False as well for what the modem's answers don't tell, or tell in
     * another form.
     */
    fun shownBy(request: QmiRequest, held: QmiHeld): Boolean = try {
        val values = valuesOf(QmiValue(request.values))
        when (request.message) {
            0x0033 -> held.selection?.let { now -> values.all { (type, bytes) -> shownBy(type, QmiValue(bytes), bytes, now) } } == true
            0x00D8 -> held.lteCells != null && held.lteCells.toSet() == values[0x01]?.let { cells -> QmiValue(cells).run { list(u8()) { u16().let { pci -> CellLock(u32().toInt() and 0xFFFF, pci) } } } }?.toSet()
            0x010E -> when (values[0x01]?.let { QmiValue(it).u32().toInt() }) {
                0 -> held.nrLock?.cells == values[0x10]?.let { cell -> QmiValue(cell).run { u16().let { pci -> skip(4); listOf(CellLock(u32().toInt(), pci)) } } }
                1 -> held.nrLock?.cells == values[0x11]?.let { list -> QmiValue(list).run { skip(1); listOf(CellLock(u32().toInt(), -1)) } }
                2 -> held.nrLock?.none == true
                else -> false
            }
            else -> false
        }
    } catch (_: QmiFormatException) {
        false
    }

    /** [shownBy] for one value of a selection preference change ([preference]). */
    private fun shownBy(type: Int, value: QmiValue, bytes: ByteArray, now: QmiSelection): Boolean = when (type) {
        // How long it lasts, and the length of the MNC.
        0x17, 0x1A -> true
        0x11 -> now.technologyBits == value.u16()
        0x12 -> now.legacy == value.u64()
        0x15, 0x24 -> now.lte == bandsOf(bytes)
        0x2B -> bandsOf(bytes).let { now.nrSa == it && now.nrNsa == it }
        0x2F -> now.nrSa == bandsOf(bytes)
        0x30 -> now.nrNsa == bandsOf(bytes)
        0x2E -> now.nrMode == QmiSelection.MODES[value.u32().toInt()]
        0x21 -> value.u32().toInt().let { asked -> now.usage?.let(QmiSelection.USAGES::get) == asked }
        0x16 -> if (value.u8() == 0) !now.network.manual else now.network.manual && now.network.mcc == value.u16() && now.network.mnc == value.u16()
        else -> false
    }

    /** Whether [request] changes the NR cell lock (re-read separately afterwards, which may take a moment). */
    fun changesNrLock(request: QmiRequest): Boolean = request.message == 0x010E

    fun attach(on: Boolean): QmiRequest = qmiRequest(0x0023) { value(0x10) { u8(if (on) 1 else 2) } }

    /** Bars NR on a network for [ms]; the bar expires by itself unless lifted earlier. */
    fun barNr(mcc: Int, mnc: Int, threeDigits: Boolean, ms: Long): QmiRequest = qmiRequest(0x00DE) {
        value(0x10) { u32(ms) }
        value(0x01) {
            u16(mcc)
            u16(mnc)
            flag(threeDigits || mnc > 99)
        }
    }

    /** LTE detach (the SIM reattaches by itself), and lifting every NR bar. */
    val LTE_DETACH = QmiRequest(0x005D)
    val LIFT_BARS = QmiRequest(0x00E0)

    /**
     * Writes the NSA and SA lists back unchanged, each on its own: a no-op that shows whether the modem accepts such
     * writes. A list the modem doesn't report isn't written.
     */
    fun probe(selection: QmiSelection): Pair<QmiRequest?, QmiRequest?> =
        selection.nrSa?.let { nrBands(BandFamily.NR_SA, it) } to selection.nrNsa?.let { nrBands(BandFamily.NR_NSA, it) }

    /**
     * Resets every band list to the hardware's: the GSM/WCDMA word, LTE, NR as one list and, unless the modem is known
     * to refuse it, as the two.
     */
    fun allBands(hardware: QmiHardware, lists: QmiNrLists?): List<QmiRequest> = buildList {
        require(hardware.lte.isNotEmpty()) { "the modem names no LTE bands of its own" }
        add(legacyBands(hardware.legacy))
        add(lteBands(hardware.lte))
        if (hardware.nr.isNotEmpty()) {
            add(nrBands(BandFamily.NR, hardware.nr))
            if (lists?.sa != false) add(nrBands(BandFamily.NR_SA, hardware.nr))
            if (lists?.nsa != false) add(nrBands(BandFamily.NR_NSA, hardware.nr))
        }
    }

    /**
     * The requests for [command], in send order; empty when it asks for nothing. [held] is the modem's current state:
     * band lists are checked against its hardware, the GSM/WCDMA word changes in one family only, and a lock is
     * released only where there is one. An NR lock also needs the band and SSB spacing: from [carriers] (the SIM's NR
     * carriers), else from the channel among the modem's bands. RRC's data for the frequency ([told], by SSB channel:
     * [com.efira.app.modem.NrFrame.ssbCarriers]) wins over the channel's. Throws [IllegalArgumentException] with the
     * reason when this modem can't do the command.
     */
    fun requests(
        command: ForcingCommand, held: QmiHeld, carriers: List<DiagNrCarrier> = emptyList(),
        told: Map<Long, com.efira.app.modem.SsbCarrier> = emptyMap(),
    ): List<QmiRequest> = when (command) {
        is ForcingCommand.Technologies -> if (command.technologies.isEmpty()) emptyList() else listOf(technologies(command.technologies))
        is ForcingCommand.Bands -> if (command.bands.isEmpty()) emptyList() else listOf(bands(command.family, command.bands, held))
        is ForcingCommand.Mode -> listOf(mode(command.mode))
        is ForcingCommand.LockCells -> command.pcis.distinct().take(MAX_CELLS).let { if (it.isEmpty()) emptyList() else listOf(lteLock(command.earfcn, it)) }
        ForcingCommand.ReleaseCells -> listOf(lteLock(0, emptyList()))
        is ForcingCommand.LockNrCell -> listOf(nrLock(command, carriers, held.hardware?.nr.orEmpty(), told))
        ForcingCommand.ReleaseNrCell -> nrRelease(held)
        is ForcingCommand.LockPlmn -> listOf(network(command))
        ForcingCommand.ReleasePlmn -> listOf(network(null))
        is ForcingCommand.Usage -> listOf(usage(command.usage))
        // GSM and 3G locks and blocked LTE channels are NV items, the blocked GSM cells a list the app keeps: ModemMonitor
        // sees to them.
        is ForcingCommand.LockCellOf, is ForcingCommand.ReleaseCellOf, is ForcingCommand.BlockGsm, is ForcingCommand.BlockLte -> emptyList()
        is ForcingCommand.Choice -> throw IllegalArgumentException("technologies, bands and mode are set one by one here")
        is ForcingCommand.Aggregation -> throw IllegalArgumentException("this modem has no aggregation switch")
        is ForcingCommand.ClearAll -> buildList {
            val state = command.state
            // Only forced items are written: each change takes the modem a while.
            if (state.technologiesForced && state.available.isNotEmpty()) add(technologies(state.openTechnologies))
            if (state.families.any(state::forced)) addAll(allBands(requireNotNull(held.hardware) { "the modem does not name its bands" }, held.nrLists))
            if (state.modeForced) add(mode(NrMode.BOTH))
            if (!state.lteCells.isNullOrEmpty()) add(lteLock(0, emptyList()))
            if (state.nrCell != null || !state.nrCells.isNullOrEmpty()) addAll(nrRelease(held))
            if (state.plmnForced) add(network(null))
            if (state.usageForced) state.usageBefore?.let { add(usage(it)) }
        }
    }

    private fun bands(family: BandFamily, bands: Set<Int>, held: QmiHeld): QmiRequest {
        val hardware = requireNotNull(held.hardware) { "the modem does not name its bands" }
        val unknown = bands - hardware.bands(family)
        require(unknown.isEmpty()) { "${family.title} bands the modem does not have: " + unknown.sorted().joinToString(", ") }
        return when (family) {
            BandFamily.LTE -> lteBands(bands)
            BandFamily.NR, BandFamily.NR_NSA, BandFamily.NR_SA -> nrBands(family, bands)
            BandFamily.GSM, BandFamily.WCDMA, BandFamily.CDMA -> {
                val word = requireNotNull(held.selection?.legacy) { "the modem does not tell its ${family.title} bands" }
                legacyBands(requireNotNull(LegacyBands.with(family, word, bands)) { "${family.title} bands the modem has no place for" })
            }
        }
    }

    private fun nrRelease(held: QmiHeld): List<QmiRequest> {
        val lock = requireNotNull(held.nrLock) { "the modem does not tell its NR cell lock" }
        return if (lock.none) emptyList() else listOf(NR_RELEASE)
    }

    private fun nrLock(
        command: ForcingCommand.LockNrCell, carriers: List<DiagNrCarrier>, nrBands: Set<Int>, told: Map<Long, com.efira.app.modem.SsbCarrier>,
    ): QmiRequest {
        // QMI sometimes names an SA cell by its carrier's channel; the lock needs the SSB's.
        val asked = command.arfcn.toLong()
        val carrier = carriers.firstOrNull { it.arfcn == asked } ?: carriers.firstOrNull { it.dlArfcn == asked }
        val arfcn = carrier?.arfcn ?: asked
        // Band: the modem's for a carrier it is on, else RRC's for the frequency, else the channel's among the modem's
        // bands (every n261 channel is also in n257, so at 28 GHz only RRC can tell).
        val frequency = told[arfcn]
        val band = carrier?.band?.takeIf { nrBandFitsArfcn(it, arfcn) } ?: frequency?.band?.takeIf { nrBandFitsArfcn(it, arfcn) } ?: nrBandForArfcn(arfcn, nrBands)
        val scs = nrSsbScsKhz(band, carrier?.scsKhz, frequency?.spacingKhz)
        val pci = command.pci ?: return nrChannelLock(arfcn, scs)
        return nrCellLock(arfcn, pci, scs, requireNotNull(band) { "NR-ARFCN $arfcn is in no NR band" })
    }

    /** Why a request failed, in one line; null on success. */
    internal fun failure(answer: QmiPipe.Answer): String? {
        val reply = answer.reply
        return when {
            reply == null -> "no answer from the modem (${answer.failure ?: "unreadable"})"
            reply.ok -> null
            else -> "the modem refused (QMI error ${reply.error})"
        }
    }

    internal fun noEffect(answer: QmiPipe.Answer): Boolean = answer.reply?.let { !it.ok && it.error == QMI_NO_EFFECT } == true

    /** The modem refused the request for what it is ([QMI_REFUSED_FOR_GOOD]): sending it again won't help. */
    internal fun refusedForGood(answer: QmiPipe.Answer): Boolean = answer.reply?.let { !it.ok && it.error in QMI_REFUSED_FOR_GOOD } == true

    /**
     * The separate NR list (SA or NSA) that [request] resets to all of [held]'s hardware NR bands while the modem has
     * not told whether it keeps that list ([QmiHeld.nrLists]): [allBands] then writes it blind. Null for any other
     * request.
     */
    internal fun blindList(request: QmiRequest, held: QmiHeld): BandFamily? {
        val nr = held.hardware?.nr?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            held.nrLists?.sa == null && request == nrBands(BandFamily.NR_SA, nr) -> BandFamily.NR_SA
            held.nrLists?.nsa == null && request == nrBands(BandFamily.NR_NSA, nr) -> BandFamily.NR_NSA
            else -> null
        }
    }

    /** The modem refused the request in its current state (e.g. radio on). */
    internal fun notNow(answer: QmiPipe.Answer): Boolean = answer.reply?.let { !it.ok && it.error == QMI_INCOMPATIBLE_STATE } == true

    /** Whether the modem itself refused (not the helper or the transport). */
    internal fun refused(answer: QmiPipe.Answer): Boolean = answer.reply?.ok == false

    /** Result of a [probe] write: true accepted (no effect counts), false refused, null no reply or not written. */
    internal fun listTaken(answer: QmiPipe.Answer?): Boolean? = answer?.reply?.let { it.ok || it.error == QMI_NO_EFFECT }

    /** As [listTaken], but false only where the modem never takes such a value: a busy one tells nothing. */
    internal fun valueTaken(answer: QmiPipe.Answer?): Boolean? = listTaken(answer)?.takeIf { it || lasting(answer) }

    /**
     * Whether the answer is final for this modem: accepted, or refused as a value it never takes. A busy modem or no
     * reply is probed again at the next app start.
     */
    internal fun lasting(answer: QmiPipe.Answer?): Boolean = answer?.reply?.let { it.ok || it.error == QMI_NO_EFFECT || it.error == QMI_MISSING_ARGUMENT } == true
}

/**
 * Changes to the modem's selection preference heard in a recorded QMI exchange, one client's of each service: requests
 * (NAS 0x0033) in the words of the commands that send them ([ForcingCommand.describe]), less what the modem already held
 * (its last NAS 0x0034 answer). A list of every band the hardware has (DMS 0x0045) is no restriction: "all", as in a
 * command that releases it.
 */
class QmiChanges {
    private var held: QmiSelection? = null
    private var hardware: QmiHardware? = null
    private val asked = HashMap<Int, List<String>>()

    /** The SIM (0-based) the network access client is bound to; null before it was bound. */
    var sim: Int? = null
        private set

    /**
     * Takes one message of [service] from its control byte on ([u8 0 a request, 2 an answer][u16 transaction][u16
     * message][u16 length][values]). Returns what a request changed, a line each, when its answer comes.
     */
    fun heard(service: Int, message: ByteArray): List<String> = try {
        val head = QmiValue(message)
        val control = head.u8()
        val transaction = head.u16()
        val id = head.u16()
        when {
            control == REQUEST && service == QmiService.NAS && id == SELECT -> {
                asked[transaction] = changes(values(head))
                emptyList()
            }
            control == REQUEST && service == QmiService.NAS && id == BIND -> {
                values(head)[0x01]?.let { sim = QmiValue(it).u8().takeIf { bound -> bound in 0..1 } }
                emptyList()
            }
            control == ANSWER -> answered(service, id, transaction, message)
            else -> emptyList()
        }
    } catch (_: QmiFormatException) {
        emptyList()
    }

    private fun answered(service: Int, id: Int, transaction: Int, message: ByteArray): List<String> {
        when {
            service == QmiService.NAS && id == QmiSelection.REQUEST.message -> QmiSelection.of(QmiReply.parse(message))?.let { held = it }
            service == QmiService.DMS && id == QmiHardware.REQUEST.message -> QmiHardware.of(QmiReply.parse(message))?.let { hardware = it }
            service == QmiService.NAS && id == SELECT -> {
                val changes = asked.remove(transaction) ?: return emptyList()
                val reply = QmiReply.parse(message)
                val refused = if (reply.ok || reply.error == QMI_NO_EFFECT) "" else " — the modem refused (QMI error ${reply.error})"
                return changes.map { it + refused }
            }
        }
        return emptyList()
    }

    private fun values(from: QmiValue): Map<Int, ByteArray> {
        from.skip(2)
        return valuesOf(from)
    }

    /** What values [QmiForcing] writes would change; others (how long a change lasts…) are left out. */
    private fun changes(values: Map<Int, ByteArray>): List<String> = buildList {
        val held = held
        for ((type, bytes) in values) {
            val value = QmiValue(bytes)
            when (type) {
                0x11 -> {
                    val bits = value.u16()
                    val technologies = QmiSelection.TECHNOLOGIES.filterValues { bits and it != 0 }.keys
                    if (technologies != held?.technologies) add(ForcingCommand.Technologies(technologies).describe())
                }
                0x12 -> {
                    val word = value.u64()
                    for (family in listOf(BandFamily.GSM, BandFamily.WCDMA)) {
                        val bands = LegacyBands.bands(family, word)
                        val before = held?.legacy?.let { LegacyBands.bands(family, it) }
                        if (bands != before) add(bands(family, bands))
                    }
                }
                0x15, 0x24 -> bandsOf(bytes).let { if (it != held?.lte) add(bands(BandFamily.LTE, it)) }
                0x2B -> bandsOf(bytes).let { if (it != held?.nrSa || it != held?.nrNsa) add(bands(BandFamily.NR, it)) }
                0x2E -> QmiSelection.MODES[value.u32().toInt()]?.let { if (it != held?.nrMode) add(ForcingCommand.Mode(it).describe()) }
            }
        }
    }

    /** A command's empty set means every band; a request's means none. */
    private fun bands(family: BandFamily, asked: Set<Int>): String {
        val every = hardware?.bands(family).orEmpty()
        return when {
            asked.isEmpty() -> family.title + " bands none"
            every.isNotEmpty() && asked.containsAll(every) -> ForcingCommand.Bands(family, emptySet()).describe()
            else -> ForcingCommand.Bands(family, asked).describe()
        }
    }

    private companion object {
        const val REQUEST = 0
        const val ANSWER = 2
        const val SELECT = 0x0033
        const val BIND = 0x0045
    }
}
