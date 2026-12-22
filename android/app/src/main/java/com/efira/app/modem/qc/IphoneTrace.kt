package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.LatLon
import com.efira.app.modem.LteCellId
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NciSplit
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.ordered
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.ModemSession
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * Turns an iPhone baseband trace into a modem log: what efira.app/mlog makes of a sysdiagnose (an iPhone with a
 * Qualcomm modem and Apple's "Baseband" logging profile stores the modem's DIAG trace in it, logs/Baseband/…-qdss).
 *
 * The trace has been through the DIAG helper's own readers in efira.app's log viewer. Line formats:
 * - `S <sim> <ms> <stats>`: the helper's "stats" reply for a SIM, once per second of modem time.
 * - `L <reply>`: its "l3" reply, the signalling and random access logs as they came.
 * - `C <sim> <ms> <B0C2 payload>`: an LTE cell's identity and network.
 * - `Q <sim> <ms> <packet>`: the hour of QMI the system log keeps around the trace ([IphoneQmi]): serving cells and
 *   their levels each second, without the modem's own figures.
 * - `T <sim> <ms> <from the phone> <message text in hex>`: the SIP dump of iOS's own IMS (ipTelephony) from the
 *   system log, turned into the modem's IMS SIP log (0x156E) that Volte.kt reads calls from, as on Android. SMS (SIP
 *   MESSAGE) stays in the browser.
 * - `P <ms> <lat> <lon>`: fixes of a GPX track sent with the archives (a sysdiagnose has no location), stored as the
 *   app stores its own.
 * With no QMI to name cells in the trace, cells come from the diagnostics: aggregated carriers and the NR leg with
 * their levels (B193, B97F etc.), measured neighbours, and an LTE cell's identity and network wherever the trace has it
 * (`C` lines or a SIB1). A reading is stored like a MediaTek one: cells with statistics beside them
 * ([Reading.Cells.stats]).
 */
object IphoneTrace {
    /**
     * Writes [lines] to [file] as a modem log; returns the number of readings. Cell identities are collected from the
     * whole trace first (serving cell info B0C2, SIB1s; NR's SIB1s with a [decoder]): while connected the modem logs these
     * only at a change, so a cell named anywhere is named throughout ([Names]).
     */
    @JvmOverloads
    fun write(lines: List<String>, file: File, meta: LogMeta, processor: ModemProcessor, decoder: MessageDecoder? = null): Int {
        val lteNames = identities(lines)
        val nrNames = nrIdentities(lines, decoder)
        // The trace second by second: readings, and signalling as it came.
        val events = ArrayList<Event>()
        var roundAt = -1L
        val round = LinkedHashMap<Int, String>()
        fun flush() {
            if (roundAt < 0 || round.isEmpty()) return
            val named = lteNames.at(roundAt)
            val nrNamed = nrNames.at(roundAt)
            val widened = round.mapValues { (_, json) -> withWidths(served(json), named) }
            val sims = widened.mapNotNull { (sim, json) ->
                val stats = runCatching { DiagStats.parse(JSONObject(json)) }.getOrNull() ?: return@mapNotNull null
                sim(sim - 1, stats, named, nrNamed)
            }
            if (sims.isNotEmpty()) {
                val stats = widened.entries.filter { (sim, _) -> sims.any { it.slot == sim - 1 } }.associate { (sim, json) -> sim - 1 to json }
                events += Event(roundAt, 1, reading = Reading.Cells(RadioSnapshot(SourceKind.QUALCOMM, roundAt, sims), stats = stats))
            }
            round.clear()
        }
        val packets = ArrayList<IphoneQmi.Packet>()
        val fixes = ArrayList<Event>()
        var said = 0L
        for (line in lines) {
            when {
                line.startsWith("S ") -> {
                    val parts = line.split(' ', limit = 4)
                    if (parts.size < 4) continue
                    val sim = parts[1].toIntOrNull() ?: continue
                    // Skip rounds without a time (the trace's clock was never set).
                    val at = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: continue
                    if (at != roundAt) flush()
                    roundAt = at
                    round[sim] = parts[3]
                }
                line.startsWith("L ") -> for (log in signalling(line.substring(2))) if (log.at > 0) events += Event(log.at, 0, signal = log)
                line.startsWith("Q ") -> IphoneQmi.packet(line)?.let(packets::add)
                line.startsWith("P ") -> place(line)?.let { (at, where) -> fixes += Event(at, -1, place = where) }
                line.startsWith("T ") -> sip(line, SIP_NUMBERS + said++)?.let { events += Event(it.at, 0, signal = it) }
            }
        }
        flush()
        // QMI from the system log supplies readings where the trace has none (the trace's are the modem's own).
        // Glued sysdiagnoses each have a trace window, minutes or hours apart; QMI fills the gaps.
        val windows = windows(events.filter { it.reading != null }.map { it.at })
        packets.sortBy { it.at }
        for ((at, sims) in IphoneQmi.readings(packets) { at -> windows.none { at >= it.first - 1000 && at <= it.last } }) {
            // A call's codec (from iOS's media session) goes into the reading's statistics, as the trace's do.
            val stats = sims.mapNotNull { sim ->
                sim.diag?.speech?.down?.let { codec -> sim.slot to IphoneQmi.speechStats(codec).toString() }
            }.toMap()
            events += Event(at, 1, reading = Reading.Cells(RadioSnapshot(SourceKind.QUALCOMM, at, sims), stats = stats))
        }
        // Track fixes within the readings' span, plus the last fix under a minute before the first reading: the map
        // places a reading at the fix before it, up to a minute old (ModemTrack). The rest of the track stays out.
        val read = events.filter { it.reading != null }.map { it.at }
        if (read.isNotEmpty()) {
            val first = read.min()
            val last = read.max()
            fixes.sortBy { it.at }
            fixes.lastOrNull { it.at in first - PLACE_LEAD_MS..first }?.let { events += it }
            events += fixes.filter { it.at in first + 1..last }
        }
        events.sortWith(compareBy<Event>({ it.at }, { it.order }))
        val session = ModemSession.live(file, meta, processor, com.efira.app.modem.sec.SdmState())
        var readings = 0
        try {
            val signals = ArrayList<QcLogRaw>()
            for (event in events) {
                if (event.signal != null) {
                    signals += event.signal
                    continue
                }
                if (signals.isNotEmpty()) {
                    session.addSignals(signals.toList())
                    signals.clear()
                }
                if (event.place != null) {
                    session.addPlace(event.at, event.place)
                    continue
                }
                session.addReading(event.reading!!)
                readings++
            }
            if (signals.isNotEmpty()) session.addSignals(signals.toList())
        } finally {
            session.close()
        }
        return readings
    }

    /** Splits reading times into windows; a gap over [WINDOW_GAP_MS] starts a new one. */
    fun windows(times: List<Long>): List<LongRange> {
        val sorted = times.sorted()
        val out = ArrayList<LongRange>()
        var start = -1L
        var last = -1L
        for (at in sorted) {
            if (start >= 0 && at - last > WINDOW_GAP_MS) {
                out += start..last
                start = -1
            }
            if (start < 0) start = at
            last = at
        }
        if (start >= 0) out += start..last
        return out
    }

    /** Trace readings come every second; separate sysdiagnoses are at least minutes apart. */
    private const val WINDOW_GAP_MS = 10_000L

    /** Base for SIP message numbers, clear of the helper's (from 1) and the band combinations' (2^40). */
    private const val SIP_NUMBERS = 1L shl 41

    /**
     * Turns a line `T <sim> <ms> <1 from the phone, 0 to it> <text in hex>` into the modem's IMS SIP log (0x156E,
     * version 1, as L3.imsSip reads it: direction at 1, no Call-ID, text length at 4 and 6, text from 16).
     */
    internal fun sip(line: String, number: Long): QcLogRaw? {
        val parts = line.split(' ', limit = 5)
        if (parts.size < 5 || parts[0] != "T") return null
        val sim = parts[1].toIntOrNull()?.takeIf { it in 1..2 } ?: return null
        val at = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
        val text = runCatching { hexToBytes(parts[4]) }.getOrNull()?.takeIf { it.isNotEmpty() && it.size <= 0xFFFF } ?: return null
        val head = ByteArray(16)
        head[0] = 1
        head[1] = if (parts[3] == "1") 1 else 0
        for (at2 in intArrayOf(4, 6)) {
            head[at2] = (text.size and 0xFF).toByte()
            head[at2 + 1] = (text.size shr 8).toByte()
        }
        return QcLogRaw(number, at, sim, L3.IMS_SIP, head + text)
    }

    /** Oldest fix before the first reading that still places it, the same limit as the map's. */
    private const val PLACE_LEAD_MS = 60_000L

    /**
     * One log entry at [at]: a reading, a signalling log or a place; [order] puts a moment's place first, then its
     * signalling.
     */
    private class Event(
        val at: Long,
        val order: Int,
        val reading: Reading.Cells? = null,
        val signal: QcLogRaw? = null,
        val place: LatLon? = null,
    )

    /** Parses a line `P <ms> <lat> <lon>` into a track fix; null if a number is invalid, off the Earth, or 0, 0. */
    internal fun place(line: String): Pair<Long, LatLon>? {
        val parts = line.split(' ')
        if (parts.size < 4 || parts[0] != "P") return null
        val at = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
        val lat = parts[2].toDoubleOrNull()?.takeIf { it.isFinite() && it in -90.0..90.0 } ?: return null
        val lon = parts[3].toDoubleOrNull()?.takeIf { it.isFinite() && it in -180.0..180.0 } ?: return null
        if (lat == 0.0 && lon == 0.0) return null
        return at to LatLon(lat, lon)
    }

    /**
     * Adds each LTE carrier's bandwidth to the statistics where the helper has none (it reads them from B184, which an
     * iPhone doesn't write) and the trace names the cell's. An NR carrier's band the helper has none for (B825 / B823,
     * which a seconds-long trace may lack) is left to the pages ([com.efira.app.modem.withNrWidths]).
     */
    internal fun withWidths(json: String, named: Map<LteCellId, Named>): String {
        val stats = runCatching { JSONObject(json) }.getOrNull() ?: return json
        var changed = false
        val carriers = stats.optJSONArray("carriers")
        for (index in 0 until (carriers?.length() ?: 0)) {
            val carrier = carriers!!.optJSONObject(index) ?: continue
            if (carrier.has("bw") || !carrier.has("earfcn") || !carrier.has("pci")) continue
            val width = named[LteCellId(carrier.optLong("earfcn"), carrier.optInt("pci"))]?.bandwidthMhz ?: continue
            carrier.put("bw", width)
            changed = true
        }
        return if (changed) stats.toString() else json
    }

    /** An NR cell by its channel and PCI. */
    data class NrCellId(val arfcn: Long, val pci: Int)

    /** A cell's identity, network, TAC and bandwidth, as named somewhere in the archive. */
    class Named(val cellId: Long?, val tac: Int?, val network: NasPlmn?, val bandwidthMhz: Double?)

    /**
     * What names each channel and PCI over a log. Over an hour's drive the same pair comes back as another station's cell,
     * so every identity is kept with the time it was named at: a pair seen under one identity has it all through, one seen
     * under several has, at any moment, the one named nearest in time, as a cell is named within a second or so of its
     * start and again while it serves.
     */
    class Names<K : Any> {
        /** One identity and when it was named, first to last, with no other in between. */
        private class Span(val from: Long, var named: Named) {
            var to = from

            fun away(at: Long): Long = if (at < from) from - at else maxOf(0, at - to)
        }

        private val spans = HashMap<K, MutableList<Span>>()
        private val now = HashMap<K, Named>()

        /** In order of time. Of the same cell (or with no identity) it fills what is not known; [better]: it goes first. */
        fun put(id: K, at: Long, named: Named, better: Boolean = false) {
            val of = spans.getOrPut(id) { ArrayList(1) }
            val last = of.lastOrNull()
            if (last == null || last.named.cellId != null && named.cellId != null && last.named.cellId != named.cellId) {
                of += Span(at, named)
                if (last == null) now[id] = named
                return
            }
            last.to = maxOf(last.to, at)
            last.named = if (better) named.filledFrom(last.named) else last.named.filledFrom(named)
            if (of.size == 1) now[id] = last.named
        }

        /** Every cell's identity at a moment; the map is the same one each time. */
        fun at(at: Long): Map<K, Named> {
            for ((id, of) in spans) if (of.size > 1) now[id] = of.minBy { it.away(at) }.named
            return now
        }
    }

    private fun Named.filledFrom(other: Named) =
        Named(cellId ?: other.cellId, tac ?: other.tac, network ?: other.network, bandwidthMhz ?: other.bandwidthMhz)

    /** A cell named at a moment, on its way into [Names], which wants them in order of time. */
    private class Said<K>(val at: Long, val id: K, val named: Named, val better: Boolean = false)

    private fun <K : Any> names(said: List<Said<K>>): Names<K> =
        Names<K>().apply { for (s in said.sortedBy { it.at }) put(s.id, s.at, s.named, s.better) }

    /**
     * Every LTE cell the archive names: from B0C2 first, else from its SIB1 (with the MIB's bandwidth if from the same
     * cell). Gaps are filled from Apple's QMI message 0x5556 in the system log ([IphoneQmi.AppleCells]: the primary
     * cell's identity and bandwidth, other carriers' bandwidths): a seconds-long trace may have neither B0C2 nor SIB1.
     */
    fun identities(lines: List<String>): Names<LteCellId> {
        val out = ArrayList<Said<LteCellId>>()
        val mib = HashMap<Int, ByteArray>()
        for (line in lines) {
            if (line.startsWith("C ")) {
                val parts = line.split(' ', limit = 4)
                if (parts.size < 4) continue
                val info = runCatching { servingCellInfo(hexToBytes(parts[3])) }.getOrNull() ?: continue
                out += Said(parts[2].toLongOrNull() ?: 0, info.first, info.second, better = true)
            } else if (line.startsWith("Q ")) {
                val packet = IphoneQmi.packet(line) ?: continue
                if (packet.service != 0x03 || packet.message != 0x5556) continue
                val cells = IphoneQmi.answer(packet)?.let(IphoneQmi.AppleCells::of) ?: continue
                cells.pcell?.let { p ->
                    val network = NasPlmn("%03d".format(p.mcc), if (p.mnc >= 100) "%03d".format(p.mnc) else "%02d".format(p.mnc))
                    out += Said(packet.at, LteCellId(p.earfcn.toLong(), p.pci), Named(p.cellId, p.tac, network, p.widthKhz?.let { it / 1000.0 }))
                }
                for (c in cells.scells) {
                    out += Said(packet.at, LteCellId(c.earfcn.toLong(), c.pci), Named(null, null, null, c.widthKhz?.let { it / 1000.0 }))
                }
            } else if (line.startsWith("L ")) {
                for (log in signalling(line.substring(2))) {
                    when (log.code) {
                        L3.LTE_MIB_LOG -> mib[log.sim] = log.payload
                        L3.LTE_RRC -> {
                            val heard = runCatching { HeardCell.of(log.payload, mib[log.sim]) }.getOrNull() ?: continue
                            out += Said(log.at, LteCellId(heard.earfcn.toLong(), heard.pci), Named(heard.cellId, heard.tac, heard.network, heard.bandwidthMhz))
                        }
                    }
                }
            }
        }
        return names(out)
    }

    /**
     * Every SA NR cell the log names: from its SIB1 ([nrSib1], with a [decoder]), and from the system log's QMI
     * ([IphoneQmi]): the system info (network, TAC, identity, with channel and PCI), else Apple's 0x5556 (the same plus
     * bandwidth). An iPhone's trace of SA rarely has any: there is no B0C2, and the SIB1 read before connecting is seldom
     * within its seconds.
     */
    fun nrIdentities(lines: List<String>, decoder: MessageDecoder? = null): Names<NrCellId> {
        val out = ArrayList<Said<NrCellId>>()
        val stream = L3Stream()
        for (line in lines) {
            if (decoder != null && line.startsWith("L ") && line.contains("\"code\":${L3.NR_RRC}")) {
                for (log in signalling(line.substring(2))) nrSib1(log, stream, decoder)?.let { (id, named) -> out += Said(log.at, id, named, better = true) }
                continue
            }
            if (!line.startsWith("Q ")) continue
            val packet = IphoneQmi.packet(line) ?: continue
            if (packet.service != 0x03) continue
            val reply = when (packet.message) {
                0x004E, 0x004D, 0x5556 -> IphoneQmi.answer(packet) ?: continue
                else -> continue
            }
            if (packet.message == 0x5556) {
                for (cell in IphoneQmi.AppleCells.of(reply)?.sa.orEmpty()) {
                    val network = NasPlmn("%03d".format(cell.mcc), if (cell.mnc >= 100) "%03d".format(cell.mnc) else "%02d".format(cell.mnc))
                    out += Said(packet.at, NrCellId(cell.arfcn.toLong(), cell.pci), Named(cell.cellId, cell.tac, network, cell.widthKhz?.let { it / 1000.0 }))
                }
            } else {
                val system = runCatching { NasSystem.of(reply) }.getOrNull() ?: continue
                if (!system.inService(Rat.NR) && !system.limited(Rat.NR)) continue
                val arfcn = system.nrArfcn?.takeIf { it > 0 } ?: continue
                val pci = system.nrPci ?: continue
                out += Said(packet.at, NrCellId(arfcn, pci), Named(system.nrCellId, system.nrTac, system.camp(Rat.NR)?.network ?: system.network, null))
            }
        }
        return names(out)
    }

    /**
     * The cell an NR SIB1 (NR RRC, BCCH-DL-SCH) names: network, tracking area and NCI of the first entry of its
     * plmn-IdentityInfoList (the cell's own network first), by the channel and PCI the log gives the message. Null for any
     * other log, and for a message that does not decode.
     */
    fun nrSib1(log: QcLogRaw, stream: L3Stream, decoder: MessageDecoder): Pair<NrCellId, Named>? = runCatching {
        if (log.code != L3.NR_RRC) return null
        val message = QcDecode.log(log, stream) as? L3Message ?: return null
        if (message.channel != "BCCH-DL-SCH" || message.line?.startsWith("SIB1") != true) return null
        val cell = NrCellId((message.arfcn ?: return null).toLong(), message.pci ?: return null)
        val tree = decoder.decode(message) ?: return null
        val id = NciSplit.ofSib1(tree).firstOrNull() ?: return null
        val tac = tree.find("plmn-IdentityInfoList")?.children?.firstOrNull()?.children?.lastOrNull { it.name == "trackingAreaCode" }?.value
        cell to Named(id.nci, tac?.let(::bitString), NasPlmn(id.mcc, id.mnc), null)
    }.getOrNull()

    /** A BIT STRING as the decoder writes it — '0101…'B, or hex and «(n bits)» — as a number; null when neither. */
    private fun bitString(value: String): Int? = when {
        Regex("'[01]{1,31}'B").matches(value) -> value.substring(1, value.length - 2).toInt(2)
        else -> value.substringBefore(' ').takeIf { Regex("[0-9a-fA-F]{1,7}").matches(it) }?.toInt(16)
    }

    /**
     * The statistics with the technology that serves alone. The helper holds the cell before for some seconds, its levels
     * too: without this an SA cell would show as NSA with a dead LTE anchor, and so would LTE just after SA. Which it is,
     * the helper says ("nr_mode", from the modem's configuration log): in SA the LTE carriers go, after leaving it the NR
     * ones. Where it doesn't, SA is NR with a primary cell of its own and no LTE carrier with a level (in NSA the anchor
     * is measured; an NR leg named by its serving cell info there must not lose it). LTE's carriers none of which is in use
     * (no level, nothing sent or received, no channel report) go in SA with no NR carrier heard, and by [lteLeft].
     */
    fun served(json: String): String {
        if ("\"carriers\":[]" in json) return json
        val stats = runCatching { JSONObject(json) }.getOrNull() ?: return json
        val nr = stats.optJSONArray("nr") ?: JSONArray()
        val carriers = stats.optJSONArray("carriers")?.takeIf { it.length() > 0 } ?: return json
        val measured = carriers.objects().any { it.opt("rsrp") is Number }
        val used = measured || carriers.objects().any { it.optInt("tb") > 0 || it.has("ul_mbps") || it.has("ul_rbs") || it.has("rank") }
        val gone = when (stats.optString("nr_mode")) {
            "left" -> "nr".takeIf { nr.length() > 0 }
            "SA" -> "carriers".takeIf { nr.length() > 0 || !used }
            "NSA" -> null
            else -> "carriers".takeIf { !measured && nr.objects().any { it.optBoolean("pcell") && !it.optBoolean("scg") } }
        } ?: "carriers".takeIf { !used && nr.length() == 0 && lteLeft(stats) } ?: return json
        return stats.put(gone, JSONArray()).toString()
    }

    /**
     * Whether the phone is off LTE though the helper still has its carriers, which it keeps as last configured: the modem is
     * deregistered (EMM state 1), or a 3G cell of the active set (0 in its fifth place) has a level.
     */
    private fun lteLeft(stats: JSONObject): Boolean {
        if (stats.optJSONObject("nas")?.optInt("emm", -1) == 1) return true
        val cells = stats.optJSONObject("wcdma")?.optJSONArray("cells") ?: return false
        return (0 until cells.length()).mapNotNull { cells.optJSONArray(it) }.any { it.optInt(4, -1) == 0 && it.opt(2) is Number }
    }

    private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

    /**
     * LTE RRC Serving Cell Info (0xB0C2): [u8 version][u16 PCI][EARFCN, UL EARFCN: u16 in versions 1 and 2, u32 in
     * 3][u8 DL and u8 UL resource blocks][u32 cell identity][u16 TAC][u32 band][u16 MCC][u8 MNC digits, from version
     * 2][u16 MNC]…; version 3 matches iOS's field test mode with the M25 modem. Version 1 does not say how many digits
     * the MNC has, so it only names a network when the MNC is unambiguously three digits (>= 100). Other versions are
     * not read.
     */
    fun servingCellInfo(payload: ByteArray): Pair<LteCellId, Named>? {
        val version = payload.firstOrNull()?.toInt()?.and(0xFF) ?: return null
        if (version !in 1..3 || payload.size < intArrayOf(23, 24, 28)[version - 1]) return null
        fun u(at: Int, size: Int): Long = (0 until size).fold(0L) { value, i -> value or ((payload[at + i].toLong() and 0xFF) shl (8 * i)) }
        val wide = if (version == 3) 4 else 0
        val pci = u(1, 2).toInt()
        val earfcn = u(3, 2 + wide / 2)
        val blocks = u(7 + wide, 1).toInt()
        val cellId = u(9 + wide, 4)
        val tac = u(13 + wide, 2).toInt()
        val mcc = u(19 + wide, 2).toInt()
        val mnc = u(if (version == 1) 21 else 22 + wide, 2).toInt()
        val digits = if (version == 1) (if (mnc >= 100) 3 else 0) else u(21 + wide, 1).toInt()
        val network = if (mcc in 1..999 && (digits == 2 && mnc < 100 || digits == 3 && mnc < 1000)) NasPlmn("%03d".format(mcc), "%0${digits}d".format(mnc)) else null
        val width = mapOf(6 to 1.4, 15 to 3.0, 25 to 5.0, 50 to 10.0, 75 to 15.0, 100 to 20.0)[blocks]
        return LteCellId(earfcn, pci) to Named(cellId, tac, network, width)
    }

    /** The logs in the helper's "l3" reply. */
    fun signalling(reply: String): List<QcLogRaw> {
        val msgs = runCatching { JSONObject(reply).optJSONArray("msgs") }.getOrNull() ?: return emptyList()
        val out = ArrayList<QcLogRaw>(msgs.length())
        for (index in 0 until msgs.length()) {
            val item = msgs.optJSONObject(index) ?: continue
            val payload = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
            out += QcLogRaw(item.optLong("n"), item.optLong("t"), item.optInt("sim", 1), item.optInt("code"), payload)
        }
        return out
    }

    /**
     * Builds a SIM's cells from the statistics alone: LTE carriers (primary first) with the NR leg, or NR alone (SA);
     * then the neighbours. Null if the modem had no carrier for it (no service, or only the other SIM's logs).
     */
    fun sim(slot: Int, stats: DiagStats, named: Map<LteCellId, Named>, nrNamed: Map<NrCellId, Named> = emptyMap()): SimRadio? {
        val lte = stats.carriers.filter { it.earfcn != null && it.pci != null }.sortedBy { it.slot }
        val nr = stats.nr.sortedWith(compareBy({ it.pcell != true }, { it.cc }))
        if (lte.isEmpty() && nr.isEmpty()) {
            return wcdmaSim(slot, stats) ?: nbiotSim(slot, stats, named) ?: gsmSim(slot, stats) ?: cdmaSim(slot, stats)
        }
        val cells = ArrayList<RadioCell>()
        for (carrier in lte) {
            val earfcn = carrier.earfcn!!.toInt()
            val primary = carrier.slot == 0
            val known = named[LteCellId(carrier.earfcn!!, carrier.pci!!)]
            cells += RadioCell(
                rat = Rat.LTE, role = if (primary) CellRole.PRIMARY else CellRole.SECONDARY,
                mcc = known?.network?.mcc, mnc = known?.network?.mnc, tac = known?.tac, cellId = known?.cellId,
                pci = carrier.pci, arfcn = earfcn, band = carrier.band ?: lteBandForEarfcn(earfcn),
                bandwidthKhz = (carrier.bandwidthMhz ?: known?.bandwidthMhz)?.let { (it * 1000).roundToInt() },
                rsrp = carrier.rsrp, rsrq = carrier.rsrq, sinr = carrier.sinr,
                cqi = carrier.cqi0?.roundToInt(),
                timingAdvance = stats.lteTimingAdvance.takeIf { primary },
            )
        }
        // With LTE, all NR carriers form the secondary leg; in SA the modem's primary carrier comes first.
        for ((index, carrier) in nr.withIndex()) {
            val primary = lte.isEmpty() && index == 0
            // SA primary cell as the system log's QMI names it: network, TAC, identity.
            val known = if (primary) nrNamed[NrCellId(carrier.arfcn, carrier.pci)] else null
            cells += RadioCell(
                rat = Rat.NR, role = if (primary) CellRole.PRIMARY else CellRole.SECONDARY,
                mcc = known?.network?.mcc, mnc = known?.network?.mnc, tac = known?.tac, cellId = known?.cellId,
                pci = carrier.pci, arfcn = carrier.arfcn.toInt(), band = carrier.band ?: soleNrBand(carrier.arfcn),
                bandwidthKhz = carrier.bandwidthMhz?.let { it * 1000 } ?: known?.bandwidthMhz?.let { (it * 1000).roundToInt() },
                rsrp = carrier.rsrp, rsrq = carrier.rsrq, sinr = carrier.sinr, cqi = carrier.cqi, beam = carrier.ssb,
                timingAdvance = stats.nrTimingAdvance.takeIf { primary },
            )
        }
        // A neighbour that is also an aggregated carrier already has its carrier row: skip it.
        for (cell in stats.lteNeighbours) {
            if (cells.any { it.rat == Rat.LTE && it.pci == cell.pci && it.arfcn?.toLong() == cell.earfcn }) continue
            cells += RadioCell(
                rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = cell.pci, arfcn = cell.earfcn.toInt(),
                band = lteBandForEarfcn(cell.earfcn.toInt()), rsrp = cell.rsrp, rsrq = cell.rsrq,
            )
        }
        for (beam in stats.nrNeighbours.orEmpty()) {
            cells += RadioCell(
                rat = Rat.NR, role = CellRole.NEIGHBOUR, pci = beam.pci, arfcn = beam.arfcn.toInt(),
                rsrp = beam.rsrp, rsrq = beam.rsrq, sinr = beam.sinr, beam = beam.beam,
            )
        }
        val mode = when {
            lte.isNotEmpty() && nr.isNotEmpty() -> NetworkMode.NR_NSA
            lte.any { it.slot > 0 && it.state == 2 } -> NetworkMode.LTE_CA
            lte.isNotEmpty() -> NetworkMode.LTE
            else -> NetworkMode.NR_SA
        }
        return SimRadio(slot + 1, slot, "", mode, cells.ordered(), diag = stats)
    }

    /** Builds a WCDMA SIM reading from 0x4xxx diagnostics when neither LTE nor NR carriers are present. */
    private fun wcdmaSim(slot: Int, stats: DiagStats): SimRadio? {
        val w = stats.wcdma ?: return null
        val id = w.cell
        val primaryMeas = id?.let { c -> w.cells.firstOrNull { it.uarfcn == c.dlUarfcn && it.psc == c.psc } }
            ?: w.cells.firstOrNull { it.set == 0 }
        val dlUarfcn = id?.dlUarfcn ?: primaryMeas?.uarfcn ?: return null
        val psc = id?.psc ?: primaryMeas?.psc ?: return null
        val cells = ArrayList<RadioCell>()
        cells += RadioCell(
            rat = Rat.WCDMA, role = CellRole.PRIMARY,
            mcc = id?.mcc, mnc = id?.mnc, tac = id?.lac, cellId = id?.cellId,
            pci = psc, arfcn = dlUarfcn, band = wcdmaBandForUarfcn(dlUarfcn),
            rsrp = primaryMeas?.rscp, rsrq = primaryMeas?.ecio, rssi = w.rssi,
            cqi = w.hsdpa?.cqi?.roundToInt(),
        )
        for (c in w.cells) {
            if (c.uarfcn == dlUarfcn && c.psc == psc) continue
            val role = if (c.set <= 1) CellRole.SECONDARY else CellRole.NEIGHBOUR
            cells += RadioCell(
                rat = Rat.WCDMA, role = role, pci = c.psc, arfcn = c.uarfcn,
                band = wcdmaBandForUarfcn(c.uarfcn),
                rsrp = c.rscp, rsrq = c.ecio,
                rssi = if (c.set == 1) w.rssiSecondary else null,
            )
        }
        return SimRadio(slot + 1, slot, "", NetworkMode.WCDMA, cells.ordered(), diag = stats)
    }

    /**
     * A GSM SIM from the 2G logs when no other technology has a cell. The serving cell is on the ARFCN of the
     * reselection values (idle), else of the cell the modem last selected (0x5134, also in a call), else of the
     * channel received on; that cell names it (BSIC, network, LAC, CI) when on the same ARFCN. Its level: the SACCH
     * report's RxLev in a call, else the reselection RxLev, else the bursts'. Neighbours: the cells around with their RX
     * power and BSIC, else the reselection neighbours with their RxLev.
     */
    private fun gsmSim(slot: Int, stats: DiagStats): SimRadio? {
        val g = stats.gsm ?: return null
        val serving = g.reselection.firstOrNull()
        val arfcn = serving?.arfcn ?: g.cell?.arfcn ?: g.dedicated?.arfcn ?: g.channels.firstOrNull()?.arfcn ?: return null
        val known = g.cell?.takeIf { it.arfcn == arfcn }
        fun dbm(rxLev: Int?): Double? = rxLev?.takeIf { it in 0..63 }?.let { it - 110.0 }
        val cells = ArrayList<RadioCell>()
        cells += RadioCell(
            rat = Rat.GSM, role = CellRole.PRIMARY, mcc = known?.mcc, mnc = known?.mnc, tac = known?.lac,
            cellId = known?.cellId?.toLong(), pci = known?.bsic, arfcn = arfcn, band = known?.band ?: gsmBandForArfcn(arfcn),
            rssi = dbm(g.dedicated?.rxLevFull) ?: dbm(serving?.rxLev?.takeIf { serving.arfcn == arfcn })
                ?: g.channels.firstOrNull { it.arfcn == arfcn }?.rxDbm,
            timingAdvance = g.dedicated?.timingAdvance ?: stats.gprs?.timingAdvance,
        )
        if (g.around.isNotEmpty()) {
            for (cell in g.around.distinctBy { it.arfcn }) {
                if (cell.arfcn == arfcn) continue
                cells += RadioCell(
                    rat = Rat.GSM, role = CellRole.NEIGHBOUR, pci = cell.bsic, arfcn = cell.arfcn, band = cell.band ?: gsmBandForArfcn(cell.arfcn),
                    rssi = cell.rxDbm,
                )
            }
        } else {
            for (cell in g.reselection.drop(1)) {
                if (cell.arfcn == arfcn) continue
                cells += RadioCell(
                    rat = Rat.GSM, role = CellRole.NEIGHBOUR, arfcn = cell.arfcn, band = gsmBandForArfcn(cell.arfcn), rssi = dbm(cell.rxLev),
                )
            }
        }
        val egprs = listOfNotNull(stats.gprs?.dlTbf, stats.gprs?.ulTbf).takeIf { it.isNotEmpty() }?.any { it.egprs }
        return SimRadio(slot + 1, slot, "", NetworkMode.GSM, cells.ordered(), diag = stats, packet = stats.gprs?.let { true }, egprs = egprs)
    }

    /**
     * A CDMA2000 SIM from 0x1xxx logs: the 1x cell (reference PN, channel, band class, RSSI, Ec/Io) and the EV-DO one,
     * both serving at once in hybrid mode; the other pilots of each active set as secondary, candidates and neighbours
     * as neighbours. EV-DO when it has a cell.
     */
    private fun cdmaSim(slot: Int, stats: DiagStats): SimRadio? {
        val cells = ArrayList<RadioCell>()
        fun add(rat: Rat, pn: Int?, channel: Int?, band: Int?, rssi: Double?, ecio: Double?, sinr: Double?, pilots: List<CdmaPilot>) {
            val serving = pn ?: pilots.firstOrNull { it.set == 0 }?.pn ?: return
            cells += RadioCell(
                rat = rat, role = CellRole.PRIMARY, pci = serving, arfcn = channel, band = band?.let(::nasCdmaBand),
                rssi = rssi, rsrq = ecio ?: pilots.firstOrNull { it.pn == serving && it.set == 0 }?.ecio, sinr = sinr,
            )
            for (pilot in pilots.distinctBy { it.pn }) {
                if (pilot.pn == serving) continue
                cells += RadioCell(
                    rat = rat, role = if (pilot.set == 0) CellRole.SECONDARY else CellRole.NEIGHBOUR, pci = pilot.pn,
                    arfcn = pilot.channel ?: channel, band = (pilot.band ?: band)?.let(::nasCdmaBand), rsrq = pilot.ecio,
                )
            }
        }
        stats.cdma?.let { add(Rat.CDMA, it.pn, it.channel, it.band, it.rssi, it.ecio, null, it.pilots) }
        stats.evdo?.let { add(Rat.EVDO, it.pn, it.channel, it.band, it.rssi, it.ecio, it.sinr, it.pilots) }
        if (cells.isEmpty()) return null
        val mode = if (cells.any { it.rat == Rat.EVDO }) NetworkMode.EVDO else NetworkMode.CDMA
        return SimRadio(slot + 1, slot, "", mode, cells.ordered(), diag = stats)
    }

    /** Builds an NB-IoT SIM reading from 0xB24x diagnostics when neither LTE, NR nor WCDMA carriers are present. */
    private fun nbiotSim(slot: Int, stats: DiagStats, named: Map<LteCellId, Named>): SimRadio? {
        val nb = stats.nbiot ?: return null
        val earfcnLong = nb.earfcn ?: return null
        val pci = nb.pci ?: return null
        val earfcn = earfcnLong.toInt()
        val known = named[LteCellId(earfcnLong, pci)]
        val cells = ArrayList<RadioCell>()
        cells += RadioCell(
            rat = Rat.LTE, role = CellRole.PRIMARY,
            mcc = known?.network?.mcc, mnc = known?.network?.mnc, tac = known?.tac, cellId = known?.cellId,
            pci = pci, arfcn = earfcn, band = lteBandForEarfcn(earfcn), bandwidthKhz = 200,
            rsrp = nb.rsrp, rsrq = nb.rsrq, rssi = nb.rssi, sinr = nb.snr,
            timingAdvance = nb.timingAdvance,
        )
        for (c in nb.cells) {
            if (c.earfcn == earfcnLong && c.pci == pci) continue
            val nEarfcn = c.earfcn.toInt()
            cells += RadioCell(
                rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = c.pci, arfcn = nEarfcn,
                band = lteBandForEarfcn(nEarfcn), rsrp = c.rsrp, rsrq = c.rsrq, rssi = c.rssi,
            )
        }
        return SimRadio(slot + 1, slot, "", NetworkMode.LTE, cells.ordered(), diag = stats)
    }
}
