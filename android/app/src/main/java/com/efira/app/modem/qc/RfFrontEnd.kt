package com.efira.app.modem.qc

/**
 * The chips around the modem's transceiver (power amplifiers, envelope trackers, antenna switches, LNAs, couplers,
 * tuners) on its RFFE buses (MIPI RF front-end control), and the transceiver on its QLink. Read-only. The list comes
 * from the modem's RF configuration (its RF card, the rfnv files), not a board scan: a Snapdragon 835 loaded with
 * another model's rfnv listed that model's chips, including ones its board lacks, while the modem found no bands.
 *
 * Two sources, in this order:
 * - [QUERY], an FTM command (DIAG subsystem 11, FTM_COMMON 20, command 1005) the modem answers online, outside factory
 *   test mode: a 17-byte header (the command echoed, its status, the RF card (u16), a byte, the platform and board the
 *   modem names (255: none), the record count), then fixed-size records, [fromModem]. A modem with QLink lists its
 *   transceiver among them (Qualcomm, product 0xFED). X52 (RF card 627): 100 records of 17 bytes, 20 of
 *   them devices, the rest 0xFF. An 18-byte record has one more byte after the revision (not seen yet).
 * - [SCAN], the file a modem writes when it scans its buses at start-up, used when the command gives nothing (older
 *   modems, X105): u32 words; a 7-word header (3rd: words per record, 4th: RF card, 5th: record count), then records
 *   with device type, index, bus, manufacturer, product, revision, default and assigned USID, [fromScan]. The first
 *   record is the transceiver, without manufacturer or product: only its type says which one, [TRANSCEIVER_TYPES].
 * A record names its device by MIPI manufacturer ID (10 bits) and product ID; outside 0x100…0x9FF it is an empty slot.
 * USID is the address the modem assigned the device on its bus ("Assigned US ID" in the modem's own report).
 *
 * The modem's own RF device report ([REPORT], text written at start; 27 KB on an X52) says more: whether the RF card
 * and each RF part started ([RfReport.failures]), the transceiver name (its "TRANSCEIVER" part, [transceivers]), each
 * chip's role ("LOGICAL DEVICES" by type: PA, ASM, LNA…), and the mmWave RF card if any ([report]). An X105 has no
 * such file. Where nothing above names the transceiver, a GNSS log does ([GNSS_STATUS], [fromGnss]).
 */
class RfFrontEnd(
    /** The RF card (the board's RF layout) the modem runs: 627 on an X52. */
    val card: Int,
    /** Platform and board as the modem names them; null if none (255) or the list came from the file. */
    val platform: Int?,
    val board: Int?,
    val devices: List<RffeDevice>,
    /** True: the modem's live answer ([QUERY]); false: the start-up file ([SCAN]), or the report alone. */
    val fromModem: Boolean,
    /** The modem's RF device report; null if none. */
    val report: RfReport? = null,
    /** The transceiver's name from the GNSS log ([RfFrontEnds.fromGnss]), where nothing else names it. */
    private val gnssTransceiver: String? = null,
) {
    /** The transceiver names ("SDR735"): the listed devices', else the report's, else the GNSS log's; empty if unnamed. */
    val transceivers: List<String>
        get() = devices.filter { it.qlink }.mapNotNull { it.chip }.distinct()
            .ifEmpty { report?.transceivers.orEmpty() }
            .ifEmpty { listOfNotNull(gnssTransceiver) }
}

/** The modem's RF device report ([RfFrontEnds.REPORT]) as [RfFrontEnds.report] reads it. */
class RfReport(
    /** The sub-6 GHz RF card ("CMW RFC HWID"): 627 on an X52; null if the report names none. */
    val card: Int?,
    /** The mmWave RF card ("MMW RFC HWID"); null if none (-1). */
    val mmWaveCard: Int?,
    /** Whether the report has start-up status lines at all; without them [failures] says nothing. */
    val toldStart: Boolean,
    /**
     * What failed to start, in the report's words: a non-success status ("RFC CMW Init Status", "RFM Init Status",
     * "RFC Common Init Status", "RFC MMW Init Status"), a part reported 0 ("RF Common Init Success", "RF QLink Init
     * Success", "TI Success (LTE)"…), or a failed RF card start step ("RFC_API_…"; "not supported" is not a failure).
     * Empty if everything reported started.
     */
    val failures: List<String>,
    /** Transceivers from its "TRANSCEIVER" part: "SDR735". */
    val transceivers: List<String>,
    /** Each chip's roles by manufacturer and product (the types of its logical devices). */
    private val roles: Map<Int, List<String>>,
) {
    /** The chip's roles in a fixed order ("PA", "PAPM", "LNA", "ASM", "XSW", "coupler"…); empty if none reported. */
    fun roles(maker: Int, product: Int): List<String> = roles[maker shl 16 or product].orEmpty()
}

/** One device of the list. */
class RffeDevice(
    /** MIPI manufacturer ID: 0x217 Qualcomm, 0x1A5 Skyworks, 0x3C6 Qorvo… */
    val maker: Int,
    val product: Int,
    /** Null if the list doesn't give it. */
    val revision: Int?,
    val bus: Int,
    /** Its bus address; null for the transceiver on QLink. */
    val usid: Int?,
    /** The transceiver on the modem's QLink, not an RFFE device; [chip] is its name, if anything gave one. */
    val qlink: Boolean = false,
    private val transceiver: String? = null,
) {
    val makerName: String? get() = RfFrontEnds.makerName(maker)

    /** The known part number for its manufacturer and product ("QET5100"); null if unknown. */
    val chip: String? get() = if (qlink) transceiver else RfFrontEnds.chipName(maker, product)

    fun named(transceiver: String?) = RffeDevice(maker, product, revision, bus, usid, qlink, transceiver)
}

object RfFrontEnds {
    /** The FTM command that asks the modem for the list. */
    val QUERY = byteArrayOf(0x4B, 0x0B, 0x14, 0x00, 0xED.toByte(), 0x03, 0, 0, 0, 0, 0, 0)

    const val SCAN = "/rfc/rffe_scan/rffe_scan.dat"
    const val REPORT = "/rfc/rfdevice_report.dat"

    /** DIAG log "GNSS PRX RF HW Status Report", about one a second while GNSS runs. */
    const val GNSS_STATUS = 0x147E

    private const val QUALCOMM = 0x217
    private const val QLINK = 0xFED
    private const val HEADER = 17
    private const val MAX_RECORDS = 4096
    private const val MAX_WORDS = 256

    /**
     * Transceivers by device type in [SCAN]. Each modem software numbers its types anew (the generic device is 0x51 on
     * an X52 and 0x61 on an X105), so a type counts only together with that file's generic one: generic to type.
     * X52: as its own report names the device; X105: as its GNSS log does.
     */
    private val TRANSCEIVER_TYPES = mapOf((0x51 to 0x24) to "SDR735", (0x61 to 0x30) to "SDR885")
    private val TRANSCEIVER_NAME = Regex("""(?:SDR|WTR)\d{3,4}[A-Z]?""")

    /** Parses the modem's reply to [QUERY]; null if it isn't one, or the modem refused. */
    fun fromModem(answer: ByteArray): RfFrontEnd? {
        if (answer.size <= 22) return null
        for (at in 0 until 6) if (answer[at] != QUERY[at]) return null
        if (answer[10].toInt() != 0) return null
        val count = u8(answer, 16)
        val record = (answer.size - HEADER) / maxOf(count, 1)
        if (record < 17) return null
        val extra = if (record >= 18) 1 else 0
        val devices = ArrayList<RffeDevice>()
        for (index in 0 until count) {
            val at = HEADER + index * record
            val maker = u16(answer, at + 1)
            val product = u16(answer, at + 3)
            val revision = u8(answer, at + 6)
            val bus = u8(answer, at + 7 + extra)
            when {
                maker == QUALCOMM && product == QLINK -> devices += RffeDevice(maker, product, null, bus, null, qlink = true)
                device(maker) -> devices += RffeDevice(maker, product, revision, bus, u8(answer, at + 8 + extra))
            }
        }
        return RfFrontEnd(u16(answer, 11), u8(answer, 14).takeIf { it != 0xFF }, u8(answer, 15).takeIf { it != 0xFF }, devices, fromModem = true)
    }

    /** Parses the modem's bus scan file ([SCAN]); null if it isn't one. */
    fun fromScan(file: ByteArray): RfFrontEnd? {
        if (file.size < 28) return null
        val words = u32(file, 8)
        val count = u32(file, 16)
        if (words !in 11..MAX_WORDS || count !in 0..MAX_RECORDS) return null
        val records = (0 until count).map { 28 + it * words * 4 }.takeWhile { it + 44 <= file.size }
        // The commonest type is the generic device: every chip without a type of its own, and the empty slots.
        val generic = records.groupingBy { u32(file, it) }.eachCount().maxByOrNull { it.value }?.key ?: -1
        val devices = ArrayList<RffeDevice>()
        for ((index, at) in records.withIndex()) {
            val type = u32(file, at)
            val bus = u32(file, at + 12)
            val maker = u32(file, at + 16)
            when {
                index == 0 && maker == 0 && type != generic ->
                    devices += RffeDevice(QUALCOMM, QLINK, null, bus, null, qlink = true, transceiver = TRANSCEIVER_TYPES[generic to type])
                // The RFFE revision register has 8 bits; an X105's RF card sets bit 31 over it for some chips.
                device(maker) -> devices += RffeDevice(maker, u32(file, at + 20), u32(file, at + 24) and 0xFF, bus, u32(file, at + 36))
            }
        }
        return RfFrontEnd(u32(file, 12), null, null, devices, fromModem = false)
    }

    /** Transceivers in the modem's RF device report ([REPORT]): "SDR735". */
    fun transceivers(report: String): List<String> {
        val names = ArrayList<String>()
        // The part's lines up to the next part ("[1] ASM"), a line of "=" or the end: "[0]   SDR735   PRESENT …".
        for (line in report.substringAfter("[0] TRANSCEIVER", "").lineSequence().drop(1)) {
            val text = line.trim()
            if (text.startsWith("=")) break
            if (!text.startsWith("[")) continue
            // A part's own title ("[1] ASM", "[2] No Devices") has no columns after it.
            if (text.split(Regex("\\s+")).size < 4) break
            if (" PRESENT " !in "$text ") continue
            text.substringAfter("] ").substringBefore(" PRESENT").trim().takeIf { it.isNotEmpty() }?.let(names::add)
        }
        return names
    }

    /**
     * The transceiver's name in a [GNSS_STATUS] log's payload: the GNSS receiver is part of the transceiver, and the log
     * names its RF chip. Versions 5 (X52) and 8 (X105) write it as text (12 bytes at 40, zero-padded:
     * "SDR735", "SDR885"), so it is looked for as text whatever the version; null where the log has none.
     */
    fun fromGnss(payload: ByteArray): String? = TRANSCEIVER_NAME.find(payload.toString(Charsets.ISO_8859_1))?.value

    /** [list] with the transceiver called [name], where nothing names it yet. */
    fun withGnss(list: RfFrontEnd, name: String): RfFrontEnd {
        if (list.transceivers.isNotEmpty()) return list
        val named = named(list, listOf(name))
        return RfFrontEnd(named.card, named.platform, named.board, named.devices, named.fromModem, named.report, name)
    }

    /** [list] with its QLink devices named after [transceivers], in order (the last name for any beyond). */
    fun named(list: RfFrontEnd, transceivers: List<String>): RfFrontEnd {
        if (transceivers.isEmpty()) return list
        var next = 0
        val devices = list.devices.map { if (it.qlink) it.named(transceivers[minOf(next++, transceivers.size - 1)]) else it }
        return RfFrontEnd(list.card, list.platform, list.board, devices, list.fromModem, list.report)
    }

    /**
     * [list] with the modem's [report] attached and its QLink devices named from it; with no list from either source,
     * the report alone under its RF card. Null if neither exists.
     */
    fun withReport(list: RfFrontEnd?, report: RfReport?): RfFrontEnd? {
        if (report == null) return list
        val base = list ?: RfFrontEnd(report.card ?: return null, null, null, emptyList(), fromModem = false)
        val named = named(base, report.transceivers)
        return RfFrontEnd(named.card, named.platform, named.board, named.devices, named.fromModem, report)
    }

    /** Parses the modem's RF device report ([REPORT]); null if the text isn't one. */
    fun report(text: String): RfReport? {
        if (!text.contains("RFC") || !text.contains("HWID") && !text.contains("LOGICAL DEVICES")) return null
        fun field(name: String): String? = Regex("""\*\*\s*${Regex.escape(name)}:\s*(\S+)""").find(text)?.groupValues?.get(1)
        val failures = ArrayList<String>()
        var told = false
        for (name in listOf("RFC CMW Init Status", "RFM Init Status", "RFC Common Init Status", "RFC MMW Init Status")) {
            val status = field(name) ?: continue
            told = true
            if (status != "N/A" && !SUCCESS.containsMatchIn(status)) failures += "$name: $status"
        }
        for (match in PART_STARTED.findAll(text)) {
            told = true
            // "TI Success (LTE)" is LTE's start, "RF QLink Init Success" QLink's.
            val part = match.groupValues[1].trim()
            if (match.groupValues[2] == "0") failures += when (part) {
                "RF Common Init Success" -> "RF common"
                "RF QLink Init Success" -> "QLink"
                else -> Regex("""TI Success \((.*)\)""").matchEntire(part)?.groupValues?.get(1) ?: part
            }
        }
        // "ALL" is 0 whenever any one is; the individual ones are more specific.
        if (failures.size > 1) failures.remove("ALL")
        for (match in API_STEP.findAll(text)) {
            told = true
            val status = match.groupValues[2]
            if (status != "RFC_API_PASS" && status != "RFC_API_NOT_SUPPORTED") failures += "${match.groupValues[1]}: $status"
        }
        return RfReport(
            card = field("CMW RFC HWID")?.toIntOrNull()?.takeIf { it >= 0 },
            mmWaveCard = field("MMW RFC HWID")?.toIntOrNull()?.takeIf { it >= 0 },
            toldStart = told,
            failures = failures.distinct(),
            transceivers = transceivers(text),
            roles = roles(text),
        )
    }

    /**
     * Logical device types by chip: under "LOGICAL DEVICES" (of the RF card and the mmWave one) each type is a heading
     * ("[1] ASM") over its devices ("[3]  GEN_ASM  PRESENT  Qualcomm (0x217)  0x0257  0x0000"; the manufacturer as a
     * name with its number, or the number alone: "966", "0").
     */
    private fun roles(text: String): Map<Int, List<String>> {
        val found = HashMap<Int, MutableSet<String>>()
        var inside = false
        var type: String? = null
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.contains("LOGICAL DEVICES")) { inside = true; type = null; continue }
            if (!inside) continue
            if (trimmed.startsWith("=") || trimmed.isEmpty() || trimmed.startsWith("-")) {
                // A new report part (a heading between "=" lines) ends the logical devices.
                if (trimmed.startsWith("=") && type != null) inside = false
                continue
            }
            val heading = ROLE_HEADING.matchEntire(trimmed)
            if (heading != null) {
                type = heading.groupValues[1].trim().takeUnless { it.equals("No Devices", ignoreCase = true) }
                continue
            }
            val device = ROLE_DEVICE.matchEntire(trimmed) ?: continue
            val maker = makerOf(device.groupValues[1]) ?: continue
            val product = device.groupValues[2].toIntOrNull(16) ?: continue
            val kind = type ?: continue
            if (maker == 0) continue
            found.getOrPut(maker shl 16 or product) { LinkedHashSet() } += ROLE_NAMES[kind] ?: kind
        }
        return found.mapValues { (_, kinds) -> kinds.sortedBy { ROLE_ORDER.indexOf(it).let { at -> if (at < 0) ROLE_ORDER.size else at } } }
    }

    /** "Qualcomm (0x217)" → 0x217, "966" → 966, "0" → 0; null for anything else. */
    private fun makerOf(text: String): Int? {
        Regex("""\(0x([0-9A-Fa-f]+)\)""").find(text)?.let { return it.groupValues[1].toIntOrNull(16) }
        return text.trim().toIntOrNull()
    }

    private val SUCCESS = Regex("SUCCE|PASS|COMPLETE")
    private val PART_STARTED = Regex("""-\s*((?:RF Common|RF QLink) Init Success|TI Success \([^)]*\)):\s*(\d)""")
    private val API_STEP = Regex("""\[\d+]\s+(RFC_API_[A-Z0-9_]+)\s+(RFC_API_[A-Z_]+)""")
    private val ROLE_HEADING = Regex("""\[\d+]\s+([A-Za-z_ ]+)""")
    private val ROLE_DEVICE = Regex("""\[\d+]\s+\S+\s+[A-Z_]+\s+(.+?)\s+0x([0-9A-Fa-f]+)\s+0x[0-9A-Fa-f]+""")
    /** Display form of the types: abbreviations as the report writes them, words in lower case. */
    private val ROLE_NAMES = mapOf("TUNER_MANAGER" to "tuner", "TUNER" to "tuner", "COUPLER" to "coupler", "THERM" to "therm", "TRANSCEIVER" to "transceiver")
    private val ROLE_ORDER = listOf("transceiver", "PA", "PAPM", "LNA", "ASM", "XSW", "coupler", "tuner", "therm")

    private fun device(maker: Int) = maker in 0x100 until 0xA00

    fun makerName(maker: Int): String? = MAKERS[maker]

    fun chipName(maker: Int, product: Int): String? = CHIPS[key(maker, product)]

    private fun key(maker: Int, product: Int) = maker shl 16 or product

    private fun u8(b: ByteArray, at: Int) = b[at].toInt() and 0xFF
    private fun u16(b: ByteArray, at: Int) = u8(b, at) or (u8(b, at + 1) shl 8)
    private fun u32(b: ByteArray, at: Int) = u16(b, at) or (u16(b, at + 2) shl 16)

    /** MIPI manufacturer IDs and names. */
    private val MAKERS = mapOf(
        73 to "Wuxi Awinic",
        263 to "Avago",
        282 to "Infineon",
        283 to "NXP",
        302 to "onsemi",
        308 to "RF Micro",
        374 to "Cypress",
        394 to "Infineon",
        421 to "Skyworks",
        432 to "Sony",
        442 to "Cypress",
        524 to "Murata",
        535 to "Qualcomm",
        584 to "TDK",
        639 to "Cavendish Kinetics",
        646 to "TriQuint",
        666 to "RDA",
        745 to "Smarter",
        780 to "Wipam",
        824 to "VanChip",
        829 to "OnMicro",
        846 to "Lansus",
        897 to "Maxscend",
        916 to "Canaantek",
        938 to "Hailo",
        955 to "Basler",
        956 to "WillSemi",
        966 to "Qorvo",
        1011 to "Radrock",
        1082 to "NR Lab",
        1097 to "Awinic",
        1238 to "Xiaomi",
    )

    /** Part numbers by manufacturer and product; "A:B" is part B inside module A. */
    private val CHIPS = mapOf(
        key(0x107, 0x0083) to "7915",
        key(0x11A, 0x000E) to "BGAU1A10",
        key(0x11A, 0x001A) to "BGS14MPA9",
        key(0x11A, 0x001C) to "BGSA141MN10",
        key(0x11A, 0x001E) to "BGS14WMA9",
        key(0x11A, 0x0032) to "BGSA143ML10",
        key(0x11A, 0x0033) to "BGS14MA11",
        key(0x11A, 0x0034) to "BGSA147ML10",
        key(0x11A, 0x004D) to "BGSC2341ML10",
        key(0x11A, 0x0053) to "BGA9H1MN9",
        key(0x11A, 0x0054) to "BGA9V1MN9",
        key(0x11A, 0x0055) to "BGA9C1MN9",
        key(0x11A, 0x005E) to "BGS14M8U9",
        key(0x11A, 0x007A) to "BGSA403ML10",
        key(0x11A, 0x0088) to "BGS1414MN20",
        key(0x11A, 0x0089) to "BGS16MN146",
        key(0x11A, 0x00CB) to "BGS18MA14",
        key(0x11A, 0x00CC) to "BGS16MA12",
        key(0x11A, 0x00CD) to "BGS18MA12",
        key(0x11A, 0x00CE) to "BGS15MU14",
        key(0x11A, 0x00D0) to "BGS15MA12",
        key(0x11A, 0x00D3) to "BGM15HA12",
        key(0x11A, 0x00E0) to "BGSX210MA18",
        key(0x11A, 0x00E1) to "BGSX28MA18",
        key(0x11A, 0x00E5) to "BGSX33MU16",
        key(0x11A, 0x00E6) to "BGSX44MA12",
        key(0x11A, 0x00E8) to "BGSX44MU18",
        key(0x11A, 0x00E9) to "BGSX24MU16",
        key(0x11A, 0x00EC) to "BGSX33M5U16",
        key(0x11A, 0x00FC) to "BGSA400ML10",
        key(0x134, 0x0015) to "8021",
        key(0x134, 0x0017) to "QM12114:QPC8020",
        key(0x134, 0x0018) to "QM12155:QPC8018Q",
        key(0x134, 0x001A) to "1660P",
        key(0x134, 0x001D) to "7921",
        key(0x134, 0x0029) to "RF6120",
        key(0x134, 0x002B) to "7941 (ES)",
        key(0x134, 0x0068) to "QM12024",
        key(0x1A5, 0x0009) to "SKY59272",
        key(0x1A5, 0x0012) to "SKY77629",
        key(0x1A5, 0x0041) to "SKY13455",
        key(0x1A5, 0x0044) to "SKY13456",
        key(0x1A5, 0x0045) to "SKY13473",
        key(0x1A5, 0x0050) to "SKY13484",
        key(0x1A5, 0x0057) to "SKY77358/11",
        key(0x1A5, 0x005D) to "SKY13491/2",
        key(0x1A5, 0x005F) to "SKY13498",
        key(0x1A5, 0x00C0) to "SKY13525/6",
        key(0x1A5, 0x00D3) to "SKY13550",
        key(0x1A5, 0x00D6) to "SKY13551",
        key(0x1A5, 0x00E1) to "SKY13713-21",
        key(0x1A5, 0x00FC) to "SKY19237",
        key(0x1B0, 0x0060) to "CXA4498GC",
        key(0x1B0, 0x023F) to "CXA4445GC",
        key(0x1B0, 0x0B47) to "CXA4454GC",
        key(0x1B0, 0x0D49) to "CXA4455ER",
        key(0x1B0, 0x1652) to "CXA4477UR",
        key(0x1B0, 0x1F5B) to "CXA4482GC",
        key(0x1B0, 0x2765) to "CXA4602UR",
        key(0x1B0, 0x2B69) to "CXA4477AUR",
        key(0x1B0, 0x2C6A) to "CXA4454AXR",
        key(0x1B0, 0x3660) to "CXA4498GC",
        key(0x1B0, 0x3A77) to "CXA4454BGC",
        key(0x20C, 0x0022) to "H88",
        key(0x20C, 0x0025) to "H82",
        key(0x20C, 0x008B) to "011",
        key(0x20C, 0x0098) to "089",
        key(0x20C, 0x00B8) to "087",
        key(0x217, 0x0000) to "QFE2035FC",
        key(0x217, 0x0001) to "QFE1520",
        key(0x217, 0x0002) to "QFE1550",
        key(0x217, 0x0003) to "QFE2520/QET4100",
        key(0x217, 0x0004) to "QFE2550",
        key(0x217, 0x0005) to "QFE3510",
        key(0x217, 0x000F) to "QLN2042",
        key(0x217, 0x0010) to "QFE1040",
        key(0x217, 0x0011) to "QFE1045",
        key(0x217, 0x0012) to "QFE1035",
        key(0x217, 0x0013) to "QFE1055",
        key(0x217, 0x0020) to "QFE2310/20/30",
        key(0x217, 0x0021) to "QFE2340",
        key(0x217, 0x0022) to "QFE3335/45",
        key(0x217, 0x0023) to "QFE3345/E",
        key(0x217, 0x0024) to "QFE3340FC",
        key(0x217, 0x0025) to "QFE3330",
        key(0x217, 0x0026) to "QFE3320",
        key(0x217, 0x0029) to "QFE3350",
        key(0x217, 0x0030) to "QFE1100",
        key(0x217, 0x0031) to "QFE2101",
        key(0x217, 0x0032) to "QFE3100",
        key(0x217, 0x0034) to "QET4101",
        key(0x217, 0x0035) to "QET5100",
        key(0x217, 0x0038) to "(QPM5677/QPM5679/QPM6585):QPM_CTRL",
        key(0x217, 0x003A) to "PMR525",
        key(0x217, 0x0040) to "QFE4335",
        key(0x217, 0x0041) to "QFE4345",
        key(0x217, 0x0048) to "QPA4360",
        key(0x217, 0x0050) to "QFE1510 v2.0",
        key(0x217, 0x0073) to "QSW8574",
        key(0x217, 0x0080) to "QAT3514",
        key(0x217, 0x0081) to "QAT3550",
        key(0x217, 0x0082) to "QAT3522",
        key(0x217, 0x0090) to "QAT3514",
        key(0x217, 0x0091) to "QAT3522 (ES)",
        key(0x217, 0x0092) to "QAT3514 (ES)",
        key(0x217, 0x00C0) to "WTR3605/3925",
        key(0x217, 0x00C8) to "WTR4905",
        key(0x217, 0x00C9) to "WTR3950 LTE-U",
        key(0x217, 0x00CA) to "WTR2955",
        key(0x217, 0x00CB) to "WTR5975",
        key(0x217, 0x00CC) to "WTR3956",
        key(0x217, 0x00E2) to "SMR525V2",
        key(0x217, 0x0101) to "QPA8820 LTE",
        key(0x217, 0x0102) to "QPA4340",
        key(0x217, 0x0103) to "QSW8870/RSW8885",
        key(0x217, 0x0120) to "QPM5670:RPA5670 (ES)/RCD5670",
        key(0x217, 0x0122) to "QPA8870",
        key(0x217, 0x0123) to "QPA5580/QPA6560",
        key(0x217, 0x0124) to "QPA6560/QFE3340FC",
        key(0x217, 0x0127) to "QPA8871",
        key(0x217, 0x012C) to "QPM4650/QPA8842",
        key(0x217, 0x012E) to "QPA2620A",
        key(0x217, 0x0142) to "QPM5679:RCD5679",
        key(0x217, 0x0144) to "QPA4580/QPA5530",
        key(0x217, 0x0149) to "QPA2620",
        key(0x217, 0x014A) to "QPA5460",
        key(0x217, 0x014B) to "QPA2630",
        key(0x217, 0x014C) to "QPA2640",
        key(0x217, 0x014F) to "QPA2625",
        key(0x217, 0x0171) to "QSW2820A/RSW4621",
        key(0x217, 0x01A1) to "QPA8820 GSM",
        key(0x217, 0x01A4) to "QPM5677:RPA5677 (ES)/QPM5679:RPA5679",
        key(0x217, 0x01A5) to "QPM6580/QPM6582",
        key(0x217, 0x01A8) to "QPM5621:RPA5621",
        key(0x217, 0x01AA) to "QPA8573/QPA8820 LTE",
        key(0x217, 0x01AB) to "QPM4850",
        key(0x217, 0x01AC) to "QPM5677:RUC5677",
        key(0x217, 0x01AD) to "QPM6585:PA:CPL:ASM",
        key(0x217, 0x01AE) to "QPA5580/QPA5581/QPA5590",
        key(0x217, 0x01C3) to "QPM8885/QPM5670:RPA5670",
        key(0x217, 0x01F0) to "QPA8801",
        key(0x217, 0x01F1) to "QPA8802",
        key(0x217, 0x01F2) to "QPA8803",
        key(0x217, 0x01F3) to "QPA8821",
        key(0x217, 0x0201) to "WTL5000",
        key(0x217, 0x0204) to "QLN2820A/QDM4870:RLN4870",
        key(0x217, 0x0205) to "QLN1020/QDM4870:RLN4870/QDM5630/QDM5631:LNA",
        key(0x217, 0x0206) to "QLN1030/QLN2830/QDM5677 (ES)",
        key(0x217, 0x0207) to "QLN1035/QDM5677 (ES)",
        key(0x217, 0x0208) to "QDM4643:RLN4850/QPM5677:RLN5677 (ES)/QDM5677 (ES)",
        key(0x217, 0x0209) to "QDM4643:RLN4850/QPM5677:RLN5677 (ES)/QDM5677 (ES)",
        key(0x217, 0x020A) to "RLN3830",
        key(0x217, 0x020C) to "QDM4643:LN4842",
        key(0x217, 0x020D) to "QDM4643:LN4842",
        key(0x217, 0x020E) to "QLN2050/QDM5625:RLN4824/QLN5020 (ES)",
        key(0x217, 0x020F) to "QDM4643:RLN4842",
        key(0x217, 0x0253) to "QPM5677:RLN5677/QDM5677",
        key(0x217, 0x0254) to "QPM5679:RLN5679/QDM5679",
        key(0x217, 0x0255) to "QPM5670:RLN5670",
        key(0x217, 0x0256) to "QLN5020",
        key(0x217, 0x0257) to "QLN5030/QDM3301:RLN5030",
        key(0x217, 0x0260) to "RLN4620/QPM5621:RLN5621/QLN5020 (ES)",
        key(0x217, 0x0261) to "RLN4640/QDM5680:LNA/QDM5681:LNA/QDM5682:LNA",
        key(0x217, 0x0263) to "QLN4650",
        key(0x217, 0x0265) to "QLN4642",
        key(0x217, 0x0267) to "QFM3801:RLN3801",
        key(0x217, 0x0269) to "QPM5679:RLN5679 (ES)/QDM5679 (ES)",
        key(0x217, 0x026A) to "QPM4850:RLN5650",
        key(0x217, 0x026C) to "RLN4841",
        key(0x217, 0x026E) to "QLN5040/QPM5670:RLN5670 (ES)/QDM5671:RLN5671",
        key(0x217, 0x026F) to "RLN5620/QDM5620/QDM5621",
        key(0x217, 0x0337) to "QET6100",
        key(0x217, 0x0338) to "(QPM5677/QPM5679/QPM6585):QPM_CTRL/PMR8255",
        key(0x217, 0x033B) to "QET6110",
        key(0x217, 0x033C) to "QET7100",
        key(0x217, 0x033D) to "QFE1035",
        key(0x217, 0x033E) to "QFE1036",
        key(0x217, 0x0401) to "QDM5625:RSW4821",
        key(0x217, 0x0402) to "QDM4870:RSW4870",
        key(0x217, 0x0403) to "QDM4870:RSW4870",
        key(0x217, 0x0408) to "RSW3870",
        key(0x217, 0x0409) to "QDM5630:RSW5872/QDM5872:RSW5872",
        key(0x217, 0x040A) to "QDM5631:RSW5872/QDM5873:RSW5872",
        key(0x217, 0x040C) to "QDM4871:RSW4871",
        key(0x217, 0x040D) to "QDM5632:RSW4871",
        key(0x217, 0x0410) to "RSW5670",
        key(0x217, 0x0411) to "QPM5670:RBD5670 (ES)",
        key(0x217, 0x0412) to "QPM5670:RSW5670/RSW5874",
        key(0x217, 0x0414) to "RSW3301 (ES)/QDM3301:ASM/QDM3302:ASM",
        key(0x217, 0x0417) to "QPM5679:RSW5679",
        key(0x217, 0x0418) to "QPM5621:RSW5621",
        key(0x217, 0x041D) to "RSW3302 (ES)/QDM3302 (ES)",
        key(0x217, 0x0475) to "QSW2630",
        key(0x217, 0x0476) to "QSW2640",
        key(0x217, 0x0477) to "QSW6310",
        key(0x217, 0x0479) to "QSW6310",
        key(0x217, 0x0490) to "RSW2635",
        key(0x217, 0x0493) to "QDM230x/QDM2313/QDM4620:RSW4621",
        key(0x217, 0x0494) to "QDM4670:RSW4670/QDM4674:RSW4670",
        key(0x217, 0x0495) to "QSW8820/QSW8870",
        key(0x217, 0x0498) to "QFM2600",
        key(0x217, 0x049A) to "QDM2310:RSW8509/QDM2311:RSW8509",
        key(0x217, 0x049B) to "RSW8683",
        key(0x217, 0x049C) to "QFM3801:RSW3801",
        key(0x217, 0x049F) to "QDM5652:RSW5652/QDM5680:RSW5652",
        key(0x217, 0x04B0) to "QPM5621:RSW5621 (ES)",
        key(0x217, 0x04D0) to "RSW5670/QDM5670/QDM5671",
        key(0x217, 0x04D1) to "QPM5677:RSW5677 (ES)/QPM5679:RSW5679 (ES)",
        key(0x217, 0x0585) to "QAT3516/QAT3518/QAT5515/QAT5516",
        key(0x217, 0x0586) to "QAT3518",
        key(0x217, 0x0588) to "QAT3519",
        key(0x217, 0x0681) to "QAT5620",
        key(0x217, 0x0683) to "QAT5655",
        key(0x217, 0x0686) to "QAT5625",
        key(0x217, 0x0687) to "QAT3555",
        key(0x217, 0x0688) to "QAT3519",
        key(0x217, 0x0689) to "QAT5515 (ES)/QAT5516/QAT5615",
        key(0x217, 0x068A) to "QAT5515",
        key(0x217, 0x068B) to "QAT5569",
        key(0x217, 0x068F) to "QAT5568/QAT5569",
        key(0x217, 0x0810) to "RLN5035 (ES)/QDM3302 (ES)",
        key(0x217, 0x0812) to "QDM5577/QDM5579",
        key(0x248, 0x0005) to "D5224/D5294",
        key(0x248, 0x0007) to "QDM3630:QSW2830",
        key(0x248, 0x0009) to "QDM3640:QSW2830",
        key(0x248, 0x007E) to "D5295/QFM2801",
        key(0x248, 0x0091) to "M622:QSW1031",
        key(0x248, 0x020A) to "QLN2820",
        key(0x248, 0x020B) to "QLN2830",
        key(0x248, 0x020C) to "QDM3640:QLN2830",
        key(0x248, 0x0260) to "QDM4620:RLN4620",
        key(0x248, 0x0261) to "RLN4640",
        key(0x286, 0x0010) to "QM52042",
        key(0x286, 0x002C) to "QM52042",
        key(0x381, 0x005E) to "MXD8686",
        key(0x3C6, 0x0001) to "QM81050",
        key(0x3C6, 0x0007) to "QM55003",
        key(0x3C6, 0x0010) to "QM57518",
        key(0x3C6, 0x0017) to "QPC8013Q/QPC8020Q/QM12114",
        key(0x3C6, 0x0018) to "QPC8014Q/QPC8018Q",
        key(0x3C6, 0x001D) to "QPC8018Q",
        key(0x3C6, 0x001E) to "QM11024/QPC1220Q",
        key(0x3C6, 0x0020) to "RF1494A",
        key(0x3C6, 0x0025) to "QM57508",
        key(0x3C6, 0x0029) to "QM11033A",
        key(0x3C6, 0x002C) to "QM75041",
        key(0x3C6, 0x0030) to "QM78207",
        key(0x3C6, 0x0042) to "QM77031",
        key(0x3C6, 0x0045) to "QM77032/QM77033D",
        key(0x3C6, 0x004C) to "QPC1251Q/QPC1252Q",
        key(0x3C6, 0x0052) to "QM56023",
    )
}
