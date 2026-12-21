package com.efira.app.modem.log

import com.efira.app.modem.ModemJournal
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.asn1.MessageFacts
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.toJson
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmIdentity
import com.efira.app.modem.sec.ShannonSource
import com.efira.app.modem.sec.SdmState
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import kotlin.random.Random
import kotlin.random.asKotlinRandom

/**
 * A copy of a log that is safe to share: it opens like any log (in older app versions too) and reveals neither where
 * the phone was nor whose it is.
 *
 * Only what is known to be safe goes in: a record kind, field or line of text not named here stays out, so nothing new
 * can slip in unnoticed. Readings are rewritten from their decoded form (never the modem's own bytes: they always hold
 * something the app doesn't read), each identity replaced by [IdMask]; signalling is masked message by message
 * ([SignalMask]). Operator, bands, channels and levels stay, or the log would be useless. Dates move to the year 2000;
 * the phone's clock keeps its pace. Left out: locations, raw DIAG samples, SIM names, what Android reported about the
 * network, and the app's free-text lines.
 *
 * Before it is handed over, the copy is read back and searched for the original's identities ([check]).
 */
object AnonymousLog {
    /** The copy still contained something from the original, so it is not handed over. */
    class Leak(what: String) : IOException("the copy still held $what")

    /** The copy's start time: 2000-01-01 00:00 UTC. */
    const val BEGINNING = 946_684_800_000L

    /**
     * Writes [source]'s anonymous copy to [target] ([progress] 0…1). Blocking. Throws [Leak] or I/O errors, and
     * [target] is deleted then.
     */
    fun make(source: File, target: File, decoder: MessageDecoder, random: Random = SecureRandom().asKotlinRandom(), progress: (Float) -> Unit = {}) {
        val opened = LogFormat.open(source)
        if (opened.chunks.isEmpty()) throw LogStore.EmptyLog()
        try {
            val known = KnownIds()
            val signals = SignalMask(decoder, known)
            // This pass's own Shannon decoder state, as a session reading the log has.
            val shannon = SdmState()
            val hearing = SignalMask.Hearing(shannon)
            val networks = HashMap<Int, HashMap<String, Int>>()
            val parts = opened.chunks.size * 3f
            var done = 0
            // The copy starts at its first kept record: older logs begin with signalling from the minutes before.
            var first = opened.meta.startedAt
            for (chunk in opened.chunks) {
                for (record in LogFormat.records(source, chunk)) {
                    learn(record, known, networks, shannon)
                    val heard = (record as? SignalRecord)?.let { hearing.of(it.raw) }
                    if (heard != null) signals.learn(heard)
                    val kept = if (record is SignalRecord) heard?.raw?.at else record.at.takeIf { record !is PlaceRecord && record !is RawsRecord && record !is IndoorRecord }
                    if (kept != null) first = minOf(first, kept)
                }
                progress(++done / parts)
            }
            val names = networks.mapValues { (_, counts) -> counts.maxBy { it.value }.key }
            val writing = Copy(IdMask(random, known, BEGINNING - first), known, signals, names, decoder, ShannonSource.likely(opened.meta.chip, opened.meta.baseband))
            write(source, target, opened, writing) { progress(++done / parts) }
            check(target, known, signals) { progress((opened.chunks.size * 2 + opened.chunks.size * it) / parts) }
        } catch (failure: Throwable) {
            target.delete()
            throw failure
        }
    }

    private fun write(source: File, target: File, opened: OpenedLog, copy: Copy, progress: () -> Unit) {
        LogWriter(target, meta(opened.meta, copy.mask.shift)).use { writer ->
            val builder = ChunkBuilder()
            fun seal() {
                builder.seal()?.let { writer.seal(it.pack()) }
            }
            for (chunk in opened.chunks) {
                for (record in LogFormat.records(source, chunk)) {
                    builder.add(copy.of(record) ?: continue)
                    if (builder.rawSize >= CHUNK_BYTES) seal()
                }
                seal()
                progress()
            }
        }
        if (LogFormat.open(target).chunks.isEmpty()) throw LogStore.EmptyLog()
    }

    /** Device and build info, needed to interpret the figures; not when, nor in which time zone. */
    private fun meta(meta: LogMeta, shift: Long) = LogMeta(
        startedAt = meta.startedAt + shift, app = meta.app, device = meta.device, android = meta.android, zone = "UTC", commit = meta.commit,
        chip = meta.chip, baseband = meta.baseband, firmware = meta.firmware, fingerprint = meta.fingerprint, helpers = meta.helpers,
        anonymous = true,
    )

    private fun learn(record: LogRecord, known: KnownIds, networks: HashMap<Int, HashMap<String, Int>>, shannon: SdmState) {
        val snapshot = snapshot(record, shannon) ?: return
        for (sim in snapshot.sims) {
            known.carriers += sim.carrier
            sim.cells.forEach(known::add)
            val primary = sim.primary ?: continue
            if (primary.mcc != null && primary.mnc != null) networks.getOrPut(sim.slot) { HashMap() }.merge("${primary.mcc}-${primary.mnc}", 1, Int::plus)
        }
    }

    /** The record's reading, decoded as the pages decode it with this pass's [shannon]; null for other record kinds. */
    private fun snapshot(record: LogRecord, shannon: SdmState): RadioSnapshot? = when (record) {
        is RoundRecord -> runCatching { QcDecode.reading(record.raw) }.getOrNull()
        is SdmRoundRecord -> runCatching { SdmDecode.reading(record.raw, shannon) }.getOrNull()
        is CellsRecord -> Reading.Cells(record.snapshot)
        else -> null
    }.let { (it as? Reading.Cells)?.snapshot }

    /** Builds the copy's records. */
    private class Copy(
        val mask: IdMask, private val known: KnownIds, private val signals: SignalMask, private val networks: Map<Int, String>,
        private val decoder: MessageDecoder,
        /** Written on a phone with a Shannon modem. */
        onShannon: Boolean,
    ) {
        private val shift = mask.shift
        private val long = long(known)
        private val bits = BitScan(known.patterns(long))
        private val shannon = SdmState()
        private val hearing = SignalMask.Hearing(shannon)

        fun of(record: LogRecord): LogRecord? = when (record) {
            is RoundRecord, is SdmRoundRecord, is CellsRecord -> reading(record)
            is StoppedRecord -> StoppedRecord(record.at + shift, record.reason)
            is NoteRecord -> note(record.text)?.let { NoteRecord(record.at + shift, record.slot, it) }
            // Only script step names: their details name servers and files, and other app lines may name anything.
            is AppRecord -> ModemJournal.SCRIPT_EVENT.matchEntire(record.text)?.let { AppRecord(record.at + shift, record.slot, it.groupValues[1]) }
            is SignalRecord -> signal(record.raw)
            // Only a moment.
            is UnmarkRecord -> UnmarkRecord(record.at + shift, record.mark + shift)
            // Raw DIAG names everything: the copy goes without it (its chunks are never read here).
            // A floor plan identifies the building as a location does: neither goes, nor the pins on it.
            is PlaceRecord, is RawsRecord, is DiagRecord, is IndoorRecord -> null
        }

        private fun signal(raw: QcLogRaw): SignalRecord? {
            val heard = hearing.of(raw) ?: return null
            (heard.log as? L3Message)?.takeIf(SdmIdentity::heeds)?.let { message ->
                val told = runCatching { facts.of(message, decoder::decode) }.getOrDefault(emptyList())
                identity.on(message.with(null, null, told))
            }
            val out = signals.masked(heard, mask) ?: return null
            val moved = QcLogRaw(out.number, out.at + shift, out.sim, out.code, out.payload)
            // Checked as it will appear in the copy: a match (a cell identity, or the phone's own number among others
            // by chance) drops the message, not the copy.
            return SignalRecord(moved).takeIf { signals.leak(moved, bits) == null }
        }

        /** Names the cells of Shannon readings, and of Android's on a Shannon phone, in order, as a session does. */
        private val identity = SdmIdentity(android = onShannon)
        private val facts = MessageFacts()

        private fun reading(record: LogRecord): LogRecord {
            val decoded = snapshot(record, shannon) ?: return StoppedRecord(record.at + shift, com.efira.app.modem.Blocked.NO_SIM)
            // Readings as the session showed them: each cell with its own identity.
            val snapshot = Reading.Cells(decoded, sdm = (record as? SdmRoundRecord)?.raw).let { SdmIdentity.with(it, identity.of(it)).snapshot }
            val stats = HashMap<Int, String>()
            val sims = snapshot.sims.map { sim ->
                // A counter that happens to equal a cell identity would look like one: drop that reading's statistics.
                sim.diag?.let { diag -> diag.toJson(mask::code).toString().takeIf { it.names(long) == null && !known.namesSomebody(it) }?.let { stats[sim.slot] = it } }
                SimRadio(
                    subscriptionId = sim.slot + 1, slot = sim.slot, carrier = networks[sim.slot] ?: "SIM ${sim.slot + 1}", mode = sim.mode,
                    cells = sim.cells.map(::cell), limited = sim.limited, packet = sim.packet, egprs = sim.egprs, carriers = sim.carriers,
                )
            }
            return CellsRecord(RadioSnapshot(snapshot.source, snapshot.takenAt + shift, sims), stats)
        }

        /** Copied field by field, so a field added to RadioCell later stays out until listed here. */
        private fun cell(cell: RadioCell) = RadioCell(
            rat = cell.rat, role = cell.role, mcc = cell.mcc, mnc = cell.mnc,
            tac = cell.tac?.let { mask.area(cell.rat, it) }, cellId = cell.cellId?.let { mask.cell(cell.rat, it) }, pci = cell.pci?.let { mask.code(cell.rat, it) },
            arfcn = cell.arfcn, band = cell.band, bandwidthKhz = cell.bandwidthKhz, rsrp = cell.rsrp, rsrq = cell.rsrq, rssi = cell.rssi, sinr = cell.sinr,
            cqi = cell.cqi, timingAdvance = cell.timingAdvance, beam = cell.beam, csiRsrp = cell.csiRsrp, csiRsrq = cell.csiRsrq, csiSinr = cell.csiSinr,
            timingAdvanceUs = cell.timingAdvanceUs, sinrReported = cell.sinrReported,
        )

        /** What was done to the modem, in the app's wording; not why it failed (that text comes from the phone). */
        private fun note(text: String): String? {
            val line = text.substringBefore(" — ")
            LOCK.matchEntire(line)?.let { match ->
                val rat = if (match.groupValues[1].startsWith("NR")) Rat.NR else Rat.LTE
                return match.groupValues[1] + PAIR.replace(match.groupValues[2]) { "${it.groupValues[1]}/${mask.code(rat, it.groupValues[2].toInt())}" }
            }
            return line.takeIf { NOTES.any { note -> note.matches(it) } && it.names(long) == null && !known.namesSomebody(it) }
        }
    }

    /**
     * Reads the copy back as anyone would: no identity of the original may be in it, as a field, at any bit of a
     * message (a cell's, the phone's IMSI, IMEI, TMSI or address, a phone number) or as a number anywhere in its texts.
     * The numbers searched for are long enough not to match by chance.
     */
    private fun check(target: File, known: KnownIds, signals: SignalMask, progress: (Float) -> Unit) {
        val opened = LogFormat.open(target)
        if (!opened.meta.anonymous || opened.meta.zone != "UTC") throw Leak("its time zone")
        val long = long(known)
        val bits = BitScan(known.patterns(long))
        val names = known.carriers.filterTo(HashSet()) { it.length > 2 }
        fun text(text: String) {
            if (text.names(long) != null) throw Leak("a cell's identity")
            if (known.namesSomebody(text)) throw Leak("a phone's number")
        }
        opened.chunks.forEachIndexed { index, chunk ->
            for (record in LogFormat.records(target, chunk)) when (record) {
                is CellsRecord -> for (sim in record.snapshot.sims) {
                    if (sim.carrier in names && !NETWORK.matches(sim.carrier)) throw Leak("a SIM's name")
                    for (cell in sim.cells) {
                        if (cell.cellId != null && cell.cellId in known.cells) throw Leak("a cell's identity")
                        if (cell.tac != null && cell.tac in known.areas) throw Leak("an area's identity")
                    }
                    record.stats.values.forEach(::text)
                }
                is NoteRecord -> text(record.text)
                is AppRecord -> text(record.text)
                is StoppedRecord, is UnmarkRecord -> Unit
                is SignalRecord -> signals.leak(record.raw, bits)?.let { throw Leak(it) }
                is PlaceRecord -> throw Leak("a place")
                is IndoorRecord -> throw Leak("a floor plan")
                is RawsRecord, is RoundRecord, is SdmRoundRecord, is DiagRecord -> throw Leak("the modem's own bytes")
            }
            progress((index + 1f) / opened.chunks.size)
        }
    }

    /** Cell identities in [known] long enough not to match by chance. */
    private fun long(known: KnownIds): Set<Long> = known.cells.filterTo(HashSet()) { it >= LONG }

    /** The first number in the text that is one of [identities]; null if none. */
    private fun String.names(identities: Set<Long>): Long? = NUMBER.findAll(this).mapNotNull { it.value.toLongOrNull() }.firstOrNull { it in identities }

    private const val CHUNK_BYTES = 512 * 1024

    /** Numbers from here on count as identities in text; smaller ones occur by chance. */
    private const val LONG = 100_000L
    private val NUMBER = Regex("""\d{6,}""")
    private val NETWORK = Regex("""\d{3}-\d{2,3}""")

    /** A cell lock note as ForcingCommand writes it: "Cell lock 1300/429, 1300/55", "NR cell lock 643296/300". */
    private val LOCK = Regex("""((?:NR c|C)ell lock )(\d+/\d+(?:, \d+/\d+)*)""")
    private val PAIR = Regex("""(\d+)/(\d+)""")
    private val NOTES = listOf(
        Regex("""Network type [A-Z0-9 +-]+"""), Regex("""[A-Za-z0-9 -]{1,12} bands (?:all|[0-9, ]+)"""), Regex("""NR [A-Za-z0-9 +/-]{1,24}"""),
        Regex("""Frequency lock \d+"""), Regex("""NR cell lock \d+"""), Regex("""(?:NR c|C)ell lock released"""), Regex("""PLMN lock released"""),
        Regex("""Clear all forcings"""), Regex("""EN-DC (?:on|off) \(Shizuku\)"""), Regex("""PS re-attach"""), Regex("""NR off and on"""),
    )
}
