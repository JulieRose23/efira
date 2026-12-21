package com.efira.app.modem.log

import com.efira.app.modem.Blocked
import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.mtk.MtkLte
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.QcRaw
import com.efira.app.modem.qc.QcSimRaw
import com.efira.app.modem.sec.SdmItem
import com.efira.app.modem.sec.SdmRaw
import com.efira.app.modem.sec.SdmSimRaw
import kotlin.math.roundToLong

/** One entry of a modem log, in arrival order; [at] is the phone's System.currentTimeMillis(). */
sealed class LogRecord {
    abstract val at: Long
}

/** A raw Qualcomm round read with root: QMI answers and DIAG statistics. */
class RoundRecord(val raw: QcRaw) : LogRecord() {
    override val at: Long get() = raw.at
}

/** A raw Shannon round read with root: the diagnostic items as the helper kept them. */
class SdmRoundRecord(val raw: SdmRaw) : LogRecord() {
    override val at: Long get() = raw.at
}

/**
 * A reading from a source that reports cells rather than raw answers: Android telephony, a debug script, a MediaTek
 * modem. A MediaTek reading's SIMs also carry the modem's statistics ([stats]: slot → DiagStats JSON), stored after the
 * cells so older apps read the cells and skip the rest.
 */
class CellsRecord(val snapshot: RadioSnapshot, val stats: Map<Int, String> = emptyMap()) : LogRecord() {
    override val at: Long get() = snapshot.takenAt
}

/** The snapshot with [stats] parsed back into its SIMs, as the source gave them live. */
internal fun RadioSnapshot.withStats(stats: Map<Int, String>): RadioSnapshot {
    if (stats.isEmpty()) return this
    return copy(sims = sims.map { sim ->
        val json = stats[sim.slot] ?: return@map sim
        sim.copy(diag = runCatching { com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject(json)) }.getOrNull() ?: sim.diag).withoutNoSinr()
    })
}

/** Drops the LTE SINRs a MediaTek modem did not compute ([MtkLte.NO_SINR]): older logs kept them as levels. */
private fun SimRadio.withoutNoSinr(): SimRadio {
    val none = MtkLte.NO_SINR.toDouble()
    return copy(
        cells = cells.map { if (it.rat == Rat.LTE && it.sinr == none) it.copy(sinr = null) else it },
        diag = diag?.let { d ->
            d.copy(carriers = d.carriers.map { c ->
                if (c.sinr == none) c.copy(sinr = null, sinrRx = c.sinrRx?.map { rx -> rx?.takeIf { it != none } }) else c
            })
        },
    )
}

/**
 * What a log keeps of a reading: the root helpers' raw answers where the source has them (a Qualcomm or Shannon round),
 * else the cells, with a MediaTek modem's statistics alongside.
 */
internal fun Reading.Cells.record(): LogRecord = raw?.let(::RoundRecord) ?: sdm?.let(::SdmRoundRecord) ?: CellsRecord(snapshot, stats)

/** The source had nothing to report: no permission, location off, or no SIM. */
class StoppedRecord(override val at: Long, val reason: Blocked) : LogRecord()

/** A raw signalling or random-access log as the diagnostics helper passed it on. */
class SignalRecord(val raw: QcLogRaw) : LogRecord() {
    override val at: Long get() = raw.at
}

/** A location fix. */
class PlaceRecord(override val at: Long, val lat: Double, val lon: Double) : LogRecord()

/** A note on a change the app made to a SIM's modem settings (a lock, a band set). */
class NoteRecord(override val at: Long, val slot: Int, val text: String) : LogRecord()

/**
 * A line about what the app went through on its way to the modem: a root helper started or replaced, root given up for
 * Android's readings, DIAG lost, a failed read ([com.efira.app.modem.ModemJournal]). [slot] is −1 when it concerns no
 * single SIM. Lets a shared log explain the state it recorded. Older apps skip these.
 */
class AppRecord(override val at: Long, val slot: Int, val text: String) : LogRecord()

/**
 * Takes back the mark made at [mark] (an [AppRecord] named [com.efira.app.modem.ModemJournal.MARK]). Older apps skip
 * these and keep the mark.
 */
class UnmarkRecord(override val at: Long, val mark: Long) : LogRecord()

/**
 * A sample of the raw, undecoded DIAG logs (Qualcomm with root): the newest payloads of the logs the readings come
 * from, those this log doesn't have yet ([RawSampler]). The readings are already in the log, decoded by the helper;
 * these show which log versions a modem writes and what they look like, so a shared log is enough to decode an
 * unknown layout. Never displayed. [helper] and [extra] are [RawSample]'s. Older apps skip these.
 */
class RawsRecord(override val at: Long, val helper: String, val extra: String, val logs: List<RawLog>) : LogRecord()

/**
 * Raw DIAG as a root helper handed it over, every log, event or frame (off by default): one reply of the helper's raw
 * stream, entries [u8 kind][u8 SIM][i64 ms][u32 length][bytes] (modemd/stream_ring.h); [source] is the modem vendor
 * ([QUALCOMM], [SHANNON], [MEDIATEK]). Stored in chunks of their own ([LogFormat.DIAG]), which nothing that reads a log
 * for its pages unpacks; [DiagExport] turns them into a QMDL, SDM or MediaTek frames file. Older apps skip these.
 */
class DiagRecord(override val at: Long, val source: Int, val entries: ByteArray) : LogRecord() {
    companion object {
        const val QUALCOMM = 1
        const val SHANNON = 2
        const val MEDIATEK = 3
        const val UNISOC = 4
    }
}

/**
 * Record encoding. Each record is its kind, its time delta from the previous record (zigzag: modem logs can be stamped
 * slightly before the reading that came first), its length (so readers skip unknown kinds) and its body. Data that
 * repeats every second is stored as a delta: a QMI answer the same length as the same SIM's previous one as its XOR
 * with it (mostly zeros, which the chunk's compression all but removes), log numbers and locations as steps. Deltas
 * never reach across chunks, so each chunk reads on its own.
 */
internal class RecordCodec {
    private var lastAt = 0L
    private var lastNumber = 0L
    private var lastLat = 0L
    private var lastLon = 0L
    private val lastFrames = HashMap<Int, ByteArray>()
    private val lastItems = HashMap<Int, ByteArray>()

    fun write(sink: ByteSink, record: LogRecord) {
        if (record is DiagRecord) {
            // Up to a megabyte or so: written straight into the chunk, bypassing the body buffer.
            sink.byte(DIAG)
            sink.zigzag(record.at - lastAt)
            lastAt = record.at
            sink.varint(1 + record.entries.size)
            sink.byte(record.source)
            sink.bytes(record.entries)
            return
        }
        val kind = when (record) {
            is RoundRecord -> ROUND
            is CellsRecord -> CELLS
            is StoppedRecord -> STOPPED
            is SignalRecord -> SIGNAL
            is PlaceRecord -> PLACE
            is NoteRecord -> NOTE
            is SdmRoundRecord -> SDM_ROUND
            is AppRecord -> APP
            is RawsRecord -> RAWS
            is DiagRecord -> DIAG
            is IndoorRecord -> INDOOR
            is UnmarkRecord -> UNMARK
        }
        sink.byte(kind)
        sink.zigzag(record.at - lastAt)
        lastAt = record.at
        // The body follows a varint length (up to three bytes), so it is built first and then copied in.
        val body = BODY.get()!!.also { it.reset() }
        when (record) {
            is RoundRecord -> round(body, record.raw)
            is CellsRecord -> {
                cells(body, record.snapshot)
                // After the cells, so older apps skip what they don't know: the statistics, then the SIMs' own flags.
                val flags = record.snapshot.sims.map(::flags)
                val flagged = flags.any { it != 0 }
                if (record.stats.isNotEmpty() || flagged) {
                    body.varint(record.stats.size)
                    for ((slot, json) in record.stats) {
                        body.zigzag(slot)
                        body.string(json)
                    }
                }
                if (flagged) for (flag in flags) body.byte(flag)
            }
            is StoppedRecord -> body.byte(BLOCKED.indexOf(record.reason))
            is SignalRecord -> {
                val raw = record.raw
                body.zigzag(raw.number - lastNumber)
                lastNumber = raw.number
                body.byte(raw.sim)
                body.u16(raw.code)
                body.varint(raw.payload.size)
                body.bytes(raw.payload)
                // After the message, so older apps skip it: the modem's own timestamp (Shannon).
                raw.tick?.let { body.varint(it) }
            }
            is PlaceRecord -> {
                val lat = (record.lat * 1e7).roundToLong()
                val lon = (record.lon * 1e7).roundToLong()
                body.zigzag(lat - lastLat)
                body.zigzag(lon - lastLon)
                lastLat = lat
                lastLon = lon
            }
            is NoteRecord -> {
                body.zigzag(record.slot)
                body.string(record.text)
            }
            is SdmRoundRecord -> sdmRound(body, record.raw)
            is AppRecord -> {
                body.zigzag(record.slot)
                body.string(record.text)
            }
            is RawsRecord -> {
                body.string(record.helper)
                body.string(record.extra)
                body.varint(record.logs.size)
                for (log in record.logs) {
                    body.u16(log.code)
                    body.varint(log.seen)
                    body.varint(log.packets.size)
                    for (packet in log.packets) {
                        // Arrival time, as an offset before the sample was taken.
                        body.zigzag(record.at - packet.at)
                        body.byte(packet.sim)
                        body.varint(packet.length)
                        body.varint(packet.bytes.size)
                        body.bytes(packet.bytes)
                    }
                }
            }
            is IndoorRecord -> indoor(body, record.step)
            is UnmarkRecord -> body.zigzag(record.mark - record.at)
            is DiagRecord -> Unit
        }
        sink.varint(body.size)
        sink.bytes(body.bytes, 0, body.size)
    }

    fun read(source: ByteSource): LogRecord? {
        val kind = source.byte()
        val at = lastAt + source.zigzag()
        lastAt = at
        val length = source.varintInt()
        val body = ByteSource(source.bytes(length))
        return when (kind) {
            ROUND -> RoundRecord(round(body, at))
            CELLS -> {
                val snapshot = cells(body, at)
                val stats = if (body.remaining > 0) runCatching { List(body.varintInt()) { body.zigzagInt() to body.string() }.toMap() }.getOrDefault(emptyMap()) else emptyMap()
                val told = if (body.remaining == snapshot.sims.size) snapshot.copy(sims = snapshot.sims.map { flagged(it, body.byte()) }) else snapshot
                CellsRecord(told.withStats(stats), stats)
            }
            STOPPED -> StoppedRecord(at, BLOCKED.getOrElse(body.byte()) { Blocked.NO_SIM })
            SIGNAL -> {
                val number = lastNumber + body.zigzag()
                lastNumber = number
                val sim = body.byte()
                val code = body.u16()
                val payload = body.bytes(body.varintInt())
                val tick = if (body.remaining > 0) runCatching { body.varint() }.getOrNull() else null
                SignalRecord(QcLogRaw(number, at, sim, code, payload, tick))
            }
            PLACE -> {
                lastLat += body.zigzag()
                lastLon += body.zigzag()
                PlaceRecord(at, lastLat / 1e7, lastLon / 1e7)
            }
            NOTE -> NoteRecord(at, body.zigzagInt(), body.string())
            SDM_ROUND -> SdmRoundRecord(sdmRound(body, at))
            APP -> AppRecord(at, body.zigzagInt(), body.string())
            RAWS -> {
                val helper = body.string()
                val extra = body.string()
                val logs = List(body.varintInt()) {
                    val code = body.u16()
                    val seen = body.varint()
                    RawLog(code, seen, List(body.varintInt()) {
                        val came = at - body.zigzag()
                        val sim = body.byte()
                        val length = body.varintInt()
                        RawPacket(came, sim, length, body.bytes(body.varintInt()))
                    })
                }
                RawsRecord(at, helper, extra, logs)
            }
            DIAG -> DiagRecord(at, body.byte(), body.bytes(length - 1))
            INDOOR -> indoor(body)?.let { IndoorRecord(at, it) }
            UNMARK -> UnmarkRecord(at, at + body.zigzag())
            // A kind from a later version: skipped.
            else -> null
        }
    }

    // ── Indoor: floor plans and pins ───────────────────────────────────────

    private fun indoor(out: ByteSink, step: IndoorStep) {
        when (step) {
            is IndoorStep.Plan -> {
                out.byte(INDOOR_PLAN)
                out.i64(step.id)
                out.string(step.name)
                out.varint(step.width)
                out.varint(step.height)
                out.string(step.route.orEmpty())
                out.varint(step.image.size)
                out.bytes(step.image)
            }
            is IndoorStep.Pin -> {
                out.byte(INDOOR_PIN)
                out.i64(step.plan)
                out.u32(step.x.toRawBits())
                out.u32(step.y.toRawBits())
                out.zigzag(step.point)
            }
            is IndoorStep.Unpin -> {
                out.byte(INDOOR_UNPIN)
                out.varint(step.index)
            }
            IndoorStep.End -> out.byte(INDOOR_END)
        }
    }

    /** Reads a step; null for a kind from a later version. */
    private fun indoor(input: ByteSource): IndoorStep? = when (input.byte()) {
        INDOOR_PLAN -> {
            val id = input.i64()
            val name = input.string()
            val width = input.varintInt()
            val height = input.varintInt()
            val route = input.string().ifEmpty { null }
            IndoorStep.Plan(id, name, width, height, input.bytes(input.varintInt()), route)
        }
        INDOOR_PIN -> IndoorStep.Pin(input.i64(), Float.fromBits(input.u32()), Float.fromBits(input.u32()), input.zigzagInt())
        INDOOR_UNPIN -> IndoorStep.Unpin(input.varintInt())
        INDOOR_END -> IndoorStep.End
        else -> null
    }

    // ── Qualcomm round read with root ───────────────────────────────────

    private fun round(out: ByteSink, raw: QcRaw) {
        out.byte(raw.sims.size)
        for (sim in raw.sims) {
            out.zigzag(sim.slot)
            out.zigzag(sim.subscriptionId)
            out.string(sim.carrier)
            out.byte(if (sim.known) 1 else 0)
            out.byte(sim.frames.size)
            for ((key, bytes) in sim.frames) {
                val id = key.toInt(16)
                out.u16(id)
                val slotKey = sim.slot * 0x10000 + id
                val before = lastFrames[slotKey]
                lastFrames[slotKey] = bytes
                if (before != null && before.size == bytes.size) {
                    out.byte(FRAME_XOR)
                    out.varint(bytes.size)
                    for (index in bytes.indices) out.byte(bytes[index].toInt() xor before[index].toInt())
                } else {
                    out.byte(FRAME_PLAIN)
                    out.varint(bytes.size)
                    out.bytes(bytes)
                }
            }
            if (sim.stats == null) {
                out.byte(0)
            } else {
                out.byte(1)
                out.string(sim.stats)
            }
        }
    }

    private fun round(input: ByteSource, at: Long): QcRaw {
        val count = input.byte()
        val sims = ArrayList<QcSimRaw>(count)
        repeat(count) {
            val slot = input.zigzagInt()
            val subscription = input.zigzagInt()
            val carrier = input.string()
            val known = input.byte() != 0
            val frameCount = input.byte()
            val frames = LinkedHashMap<String, ByteArray>()
            repeat(frameCount) {
                val id = input.u16()
                val mode = input.byte()
                val bytes = input.bytes(input.varintInt())
                val slotKey = slot * 0x10000 + id
                if (mode == FRAME_XOR) {
                    val before = lastFrames[slotKey]
                    if (before != null && before.size == bytes.size) for (index in bytes.indices) bytes[index] = (bytes[index].toInt() xor before[index].toInt()).toByte()
                }
                lastFrames[slotKey] = bytes
                frames["%04x".format(id)] = bytes
            }
            val stats = if (input.byte() != 0) input.string() else null
            sims += QcSimRaw(slot, subscription, carrier, known, frames, stats)
        }
        return QcRaw(at, sims)
    }

    // ── Shannon round read with root ────────────────────────────────────
    // An item the same length as the same SIM's previous one with its key is stored XORed with it, like QMI answers.

    private fun sdmRound(out: ByteSink, raw: SdmRaw) {
        out.varint(raw.icd)
        out.byte(raw.sims.size)
        for (sim in raw.sims) {
            out.zigzag(sim.slot)
            out.zigzag(sim.subscriptionId)
            out.string(sim.carrier)
            out.byte(if (sim.known) 1 else 0)
            out.varint(sim.items.size)
            for ((key, item) in sim.items) {
                out.u16(key)
                out.varint(item.ageMs)
                val bytes = item.bytes
                val slotKey = sim.slot * 0x10000 + key
                val before = lastItems[slotKey]
                lastItems[slotKey] = bytes
                if (before != null && before.size == bytes.size) {
                    out.byte(FRAME_XOR)
                    out.varint(bytes.size)
                    for (index in bytes.indices) out.byte(bytes[index].toInt() xor before[index].toInt())
                } else {
                    out.byte(FRAME_PLAIN)
                    out.varint(bytes.size)
                    out.bytes(bytes)
                }
            }
        }
    }

    private fun sdmRound(input: ByteSource, at: Long): SdmRaw {
        val icd = input.varintInt()
        val sims = ArrayList<SdmSimRaw>()
        repeat(input.byte()) {
            val slot = input.zigzagInt()
            val subscription = input.zigzagInt()
            val carrier = input.string()
            val known = input.byte() != 0
            val items = LinkedHashMap<Int, SdmItem>()
            repeat(input.varintInt()) {
                val key = input.u16()
                val age = input.varintInt()
                val mode = input.byte()
                val bytes = input.bytes(input.varintInt())
                val slotKey = slot * 0x10000 + key
                if (mode == FRAME_XOR) {
                    val before = lastItems[slotKey]
                    if (before != null && before.size == bytes.size) for (index in bytes.indices) bytes[index] = (bytes[index].toInt() xor before[index].toInt()).toByte()
                }
                lastItems[slotKey] = bytes
                items[key] = SdmItem(age, bytes)
            }
            sims += SdmSimRaw(slot, subscription, carrier, known, items)
        }
        return SdmRaw(at, icd, sims)
    }

    // ── Cells from sources without raw answers ──────────────────────────

    private fun cells(out: ByteSink, snapshot: RadioSnapshot) {
        out.byte(SOURCES.indexOf(snapshot.source))
        out.byte(snapshot.sims.size)
        for (sim in snapshot.sims) {
            out.zigzag(sim.subscriptionId)
            out.zigzag(sim.slot)
            out.string(sim.carrier)
            out.byte(MODES.indexOf(sim.mode))
            out.varint(sim.cells.size)
            for (cell in sim.cells) cell(out, cell)
        }
    }

    private fun cells(input: ByteSource, at: Long): RadioSnapshot {
        val source = SOURCES.getOrElse(input.byte()) { SourceKind.ANDROID }
        val sims = ArrayList<SimRadio>()
        repeat(input.byte()) {
            val subscription = input.zigzagInt()
            val slot = input.zigzagInt()
            val carrier = input.string()
            val mode = MODES.getOrElse(input.byte()) { NetworkMode.NONE }
            val cells = List(input.varintInt()) { cell(input) }
            sims += SimRadio(subscription, slot, carrier, mode, cells)
        }
        return RadioSnapshot(source, at, sims)
    }

    /**
     * SIM flags stored beside its cells, one bit each: limited service; on GSM, whether packet-data registration is
     * reported, and its value; the same for EDGE. The top three bits: the carrier count Android reports (2–7, more as
     * 7; 0 for none).
     */
    private fun flags(sim: SimRadio): Int = (if (sim.limited) 1 else 0) or
        (if (sim.packet != null) 2 else 0) or (if (sim.packet == true) 4 else 0) or
        (if (sim.egprs != null) 8 else 0) or (if (sim.egprs == true) 16 else 0) or
        ((sim.carriers?.takeIf { it >= 2 }?.coerceAtMost(7) ?: 0) shl 5)

    private fun flagged(sim: SimRadio, flags: Int): SimRadio = sim.copy(
        limited = flags and 1 != 0,
        packet = if (flags and 2 != 0) flags and 4 != 0 else null,
        egprs = if (flags and 8 != 0) flags and 16 != 0 else null,
        carriers = ((flags shr 5) and 7).takeIf { it >= 2 },
    )

    /** A cell: RAT, role, then a bitmask of the fields present and those fields; levels in tenths of a dB. */
    private fun cell(out: ByteSink, cell: RadioCell) {
        out.byte(RATS.indexOf(cell.rat))
        out.byte(ROLES.indexOf(cell.role))
        val fields = listOf<Any?>(
            cell.mcc, cell.mnc, cell.tac, cell.cellId, cell.pci, cell.arfcn, cell.band, cell.bandwidthKhz,
            cell.rsrp, cell.rsrq, cell.rssi, cell.sinr, cell.cqi, cell.timingAdvance,
            // Added later: NR CSI levels (from Android). Older readers skip them as numbers.
            cell.csiRsrp, cell.csiRsrq, cell.csiSinr, cell.beam,
            // Later still: Android's NR timing advance in µs, and 1 when the SINR comes from the signal report. Older
            // readers skip them.
            cell.timingAdvanceUs, if (cell.sinrReported) 1 else null,
        )
        var mask = 0L
        fields.forEachIndexed { index, value -> if (value != null) mask = mask or (1L shl index) }
        out.varint(mask)
        for (value in fields) when (value) {
            null -> Unit
            is String -> out.string(value)
            is Int -> out.zigzag(value)
            is Long -> out.zigzag(value)
            is Double -> out.zigzag((value * 10).roundToLong())
        }
    }

    private fun cell(input: ByteSource): RadioCell {
        val rat = RATS.getOrElse(input.byte()) { Rat.LTE }
        val role = ROLES.getOrElse(input.byte()) { CellRole.NEIGHBOUR }
        val mask = input.varint()
        fun has(index: Int) = mask and (1L shl index) != 0L
        fun text(index: Int) = if (has(index)) input.string() else null
        fun int(index: Int) = if (has(index)) input.zigzagInt() else null
        fun long(index: Int) = if (has(index)) input.zigzag() else null
        fun level(index: Int) = if (has(index)) input.zigzag() / 10.0 else null
        val cell = RadioCell(
            rat = rat, role = role, mcc = text(0), mnc = text(1), tac = int(2), cellId = long(3), pci = int(4),
            arfcn = int(5), band = int(6), bandwidthKhz = int(7), rsrp = level(8), rsrq = level(9), rssi = level(10),
            sinr = level(11), cqi = int(12), timingAdvance = int(13), csiRsrp = level(14), csiRsrq = level(15), csiSinr = level(16), beam = int(17),
            timingAdvanceUs = int(18), sinrReported = int(19) == 1,
        )
        // Fields from a later version, all numbers: skipped.
        for (index in 20 until 64) if (has(index)) input.varint()
        return cell
    }

    private companion object {
        const val ROUND = 1
        const val CELLS = 2
        const val STOPPED = 3
        const val SIGNAL = 4
        const val PLACE = 5
        const val NOTE = 6
        const val SDM_ROUND = 7
        const val APP = 8
        const val RAWS = 9
        const val DIAG = 10
        const val INDOOR = 11
        const val UNMARK = 12

        const val INDOOR_PLAN = 0
        const val INDOOR_PIN = 1
        const val INDOOR_UNPIN = 2
        const val INDOOR_END = 3

        const val FRAME_PLAIN = 0
        const val FRAME_XOR = 1

        // File codes are positions in these lists: only ever append new values.
        val SOURCES = listOf(SourceKind.ANDROID, SourceKind.QUALCOMM, SourceKind.SCRIPT, SourceKind.SHANNON, SourceKind.MEDIATEK, SourceKind.SHIZUKU, SourceKind.UNISOC, SourceKind.RECORDED)
        val MODES = listOf(NetworkMode.NONE, NetworkMode.GSM, NetworkMode.WCDMA, NetworkMode.LTE, NetworkMode.LTE_CA, NetworkMode.NR_NSA, NetworkMode.NR_SA, NetworkMode.CDMA, NetworkMode.EVDO)
        val RATS = listOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR, Rat.CDMA, Rat.EVDO)
        val ROLES = listOf(CellRole.PRIMARY, CellRole.SECONDARY, CellRole.NEIGHBOUR)
        val BLOCKED = listOf(Blocked.PERMISSION, Blocked.LOCATION_OFF, Blocked.NO_SIM)

        /** Buffer for a record's body, built before its length is known. */
        val BODY = ThreadLocal.withInitial { ByteSink(8192) }
    }
}
