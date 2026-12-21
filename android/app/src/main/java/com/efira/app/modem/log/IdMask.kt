package com.efira.app.modem.log

import com.efira.app.modem.NciSplit
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * Stand-ins for identities in an anonymous log ([AnonymousLog]): the same stand-in for the same identity throughout the
 * log, so a cell stays one cell and a station's cells stay together, with nothing of the real identity in it. eNB, gNB
 * and RNC cells and areas are numbered in order of appearance, skipping numbers that are real in this log ([known]);
 * PCI, PSC and BSIC are shuffled. Another log, or the same one again, gets different numbers: nothing ties two copies
 * together.
 */
internal class IdMask(
    random: Random, private val known: KnownIds,
    /** Offset added to the log's times, ms. */
    val shift: Long = 0,
) {
    private val lte = shuffled(504, random)
    private val nr = shuffled(1008, random)
    private val umts = shuffled(512, random)
    private val gsm = shuffled(64, random)
    private val cdma = shuffled(512, random)
    private val areas = HashMap<String, Numbers>()
    private val stations = HashMap<Rat, Numbers>()
    private val cells = HashMap<String, Numbers>()

    /** Stand-in numbers handed out so far, from [from] on, skipping [taken]. */
    private class Numbers(private val from: Long = 1, private val taken: (Long) -> Boolean = { false }) {
        private val given = HashMap<Long, Long>()
        private var next = from

        fun of(value: Long): Long = given.getOrPut(value) {
            while (taken(next)) next++
            next++
        }
    }

    private val key = random.nextBytes(32)
    private val mac by lazy { Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) } }
    private val amfKey = random.nextLong()

    /**
     * Stand-in for a connection or phone number ([bits] wide): a keyed HMAC, so different values differ and equal ones
     * match, and the phone's own numbers stay distinguishable from others'.
     */
    fun temporary(value: Long, bits: Int): Long {
        val bytes = mac.doFinal(ByteArray(9) { if (it == 8) bits.toByte() else (value ushr (8 * it)).toByte() })
        var out = 0L
        for (index in 0 until 8) out = (out shl 8) or (bytes[index].toLong() and 0xFF)
        return if (bits >= 64) out else out and ((1L shl bits) - 1)
    }

    private val dialogs = HashMap<String, Int>()
    private val sequences = HashMap<String, Int>()

    /** Stand-ins for a SIP dialog's Call-ID and for a sequence number in it, numbered in order of appearance. */
    fun dialog(id: String): Int = dialogs.getOrPut(id) { dialogs.size + 1 }
    fun sequence(number: String): Int = sequences.getOrPut(number) { sequences.size + 1 }

    /** An AMF identifier: set and pointer (16 bits), or with the region before them (24). */
    fun amf(value: Long, bits: Int): Long = (value xor amfKey) and ((1L shl bits) - 1)

    /** A 5G-S-TMSI: the AMF's 16 bits (or the low ones, for a 39-bit piece) and the 32-bit 5G-TMSI. */
    fun amfTmsi(value: Long, bits: Int): Long {
        val amf = amf((value ushr 32) and 0xFFFF, 16) and ((1L shl (bits - 32)) - 1)
        return (amf shl 32) or temporary(value and 0xFFFFFFFFL, 32)
    }

    /** A PCI (LTE, NR), PSC (UMTS), BSIC (GSM) or PN offset (CDMA, 1xEV). */
    fun code(rat: Rat, value: Int): Int {
        val table = when (rat) {
            Rat.LTE -> lte
            Rat.NR -> nr
            Rat.WCDMA -> umts
            Rat.GSM -> gsm
            Rat.CDMA, Rat.EVDO -> cdma
        }
        return table[Math.floorMod(value, table.size)]
    }

    /** A TAC, LAC or NID; 2G and 3G share one numbering, CDMA and 1xEV another. */
    fun area(rat: Rat, value: Int): Int {
        val family = when (rat) {
            Rat.GSM -> Rat.WCDMA
            Rat.EVDO -> Rat.CDMA
            else -> rat
        }
        return areas.getOrPut(family.name) { Numbers { it.toInt() in known.areas } }.of(value.toLong()).toInt()
    }

    /**
     * A cell identity. LTE: another eNB, keeping the cell's local number (it tells the carrier, not the place). NR:
     * another gNB (its length from the log's own NCIs), cells counted from 0, the number placed where the longest cell
     * field leaves it whole, so it reads as one gNB's cells whatever gNB length the reader assumes. 3G: another RNC and
     * CID; 2G: another CI.
     */
    fun cell(rat: Rat, value: Long): Long = when (rat) {
        Rat.LTE -> {
            val station = stations.getOrPut(rat) { Numbers { enb -> known.cells.any { it ushr 8 == enb } } }.of(value ushr 8)
            (station shl 8) or (value and 0xFF)
        }
        Rat.NR -> {
            val cellBits = NciSplit.NCI_BITS - known.gnbBits(value)
            val station = stations.getOrPut(rat) { Numbers { gnb -> known.cells.any { it ushr NR_CELL_BITS == gnb } } }.of(value ushr cellBits)
            (station shl NR_CELL_BITS) or (cells.getOrPut("nr $station") { Numbers(from = 0) }.of(value) and ((1L shl NR_CELL_BITS) - 1))
        }
        Rat.WCDMA, Rat.GSM -> if (value > 0xFFFF) {
            val station = if (rat == Rat.WCDMA) rnc(value ushr 16) else 1
            (station shl 16) or cells.getOrPut("$rat $station") { Numbers() }.of(value and 0xFFFF)
        } else {
            cells.getOrPut("$rat") { Numbers { it in known.cells } }.of(value)
        }
        Rat.CDMA, Rat.EVDO -> cells.getOrPut("cdma") { Numbers { it in known.cells } }.of(value)
    }

    /** Stand-in for an RNC id, consistent with its cells' identities. */
    fun rnc(value: Long): Long = stations.getOrPut(Rat.WCDMA) { Numbers { rnc -> known.cells.any { it ushr 16 == rnc } } }.of(value)

    private companion object {
        /** NCI cell bits left by the shortest gNB id. */
        val NR_CELL_BITS = NciSplit.NCI_BITS - NciSplit.LENGTHS.first

        fun shuffled(size: Int, random: Random): IntArray = IntArray(size) { it }.also { it.shuffle(random) }
    }
}

/** The identities in a log, which its anonymous copy must not contain. */
internal class KnownIds {
    val cells = HashSet<Long>()
    val areas = HashSet<Int>()

    /** Each NR cell's network by NCI, from the first reading with it. */
    private val networks = HashMap<Long, String>()
    private val lengths by lazy {
        networks.entries.groupBy({ it.value }, { it.key }).mapValues { (_, ncis) -> NciSplit.guess(ncis)?.takeIf { it.sure }?.bits ?: NciSplit.DEFAULT }
    }

    fun add(cell: RadioCell) {
        cell.cellId?.let { cell(cell.rat, it, "${cell.mcc}-${cell.mnc}") }
        cell.tac?.let { areas += it }
    }

    /** Adds a cell identity, plus the [network] for NR. */
    fun cell(rat: Rat, id: Long, network: String) {
        cells += id
        if (rat == Rat.NR) networks.putIfAbsent(id, network)
    }

    /** gNB id length in bits for [nci], inferred from the log's own cells of that network. */
    fun gnbBits(nci: Long): Int = networks[nci]?.let { lengths[it] } ?: NciSplit.DEFAULT

    /** SIM display names on the phone. */
    val carriers = HashSet<String>()

    /** Numbers of the phone and of whoever it talked to (IMSI, IMEI, phone numbers), as digits. */
    val digits = HashSet<String>()

    /** The phone's temporary identities (TMSI, P-TMSI, M-TMSI, 5G-TMSI), 32 bits each. */
    val temporary = HashSet<Long>()

    /** Addresses the network assigned: IPv4, and IPv6 interface identifiers (64 bits). */
    val ipv4 = HashSet<Long>()
    val interfaces = HashSet<Long>()

    fun identity(number: String) {
        val digits = number.filter { it in '0'..'9' }
        if (digits.length >= LEAST_DIGITS) this.digits += digits
    }

    /**
     * A PDN, PDU session or PDP context address, in the network's octets: IPv4 (4); an IPv6 interface identifier (8;
     * 24 with the SMF's link-local address after it in 5G); both, identifier first (12, 28); a full IPv6 address (16);
     * IPv4 then IPv6 (20, 2G and 3G).
     */
    fun address(octets: ByteArray) {
        fun value(from: Int, count: Int) = (from until from + count).fold(0L) { value, at -> (value shl 8) or (octets[at].toLong() and 0xFF) }
        when (octets.size) {
            4 -> ipv4 += value(0, 4)
            8, 24 -> interfaces += value(0, 8)
            12, 28 -> {
                interfaces += value(0, 8)
                ipv4 += value(8, 4)
            }
            16 -> interfaces += value(8, 8)
            20 -> {
                ipv4 += value(0, 4)
                interfaces += value(12, 8)
            }
        }
        ipv4.remove(0L)
        interfaces.remove(0L)
    }

    /**
     * Bit patterns to search a copy for at any bit offset, by width: [cells] (identities long enough not to match by
     * chance) as ECIs and NCIs, the phone's temporary identities and addresses, and the numbers' digits as messages
     * encode them ([Digits.patterns]).
     */
    fun patterns(cells: Set<Long>): Map<Int, Set<Long>> {
        val out = HashMap<Int, HashSet<Long>>()
        fun add(width: Int, value: Long) {
            if (value != 0L && zeros(width, value) < SPARSE) out.getOrPut(width) { HashSet() } += value
        }
        for (cell in cells) {
            add(28, cell)
            add(36, cell)
        }
        for (tmsi in temporary) if (tmsi != 0xFFFFFFFFL) add(32, tmsi)
        for (address in ipv4) add(32, address)
        for (identifier in interfaces) add(64, identifier)
        for (number in digits) Digits.patterns(number, ::add)
        return out
    }

    /** True if [text] (statistics, a note) contains one of the numbers; numbers that long rarely appear there. */
    fun namesSomebody(text: String): Boolean = digits.isNotEmpty() && LONG_NUMBER.containsMatchIn(text) && digits.any { it in text }

    companion object {
        /** Shorter numbers aren't an IMSI, IMEI or full phone number (and would match by chance). */
        const val LEAST_DIGITS = 9
        private val LONG_NUMBER = Regex("""\d{$LEAST_DIGITS,}""")

        /**
         * Patterns with this many zero bits in a row aren't searched for: the copy is full of zeroed fields, and such a
         * pattern matches wherever one ends next to a bit or two (an IPv6 interface identifier "::2" given to every
         * phone dropped 1 660 of 103 696 messages of an 8-hour drive). A phone's own number hardly ever has such a run.
         */
        private const val SPARSE = 24

        /** The longest run of zero bits in the low [width] bits of [value]. */
        private fun zeros(width: Int, value: Long): Int {
            var longest = 0
            var run = 0
            for (bit in width - 1 downTo 0) {
                if (value ushr bit and 1L == 0L) run++ else run = 0
                longest = maxOf(longest, run)
            }
            return longest
        }
    }
}
