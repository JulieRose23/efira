package com.efira.app.modem.sec

import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.lteBandsForEarfcn
import com.efira.app.modem.qc.nrBandsForArfcn

/**
 * Gives a Shannon reading's primary cell its own identity (ECI or NCI, and TAC). The modem reports where the phone is and
 * which cell that is in separate records, and around a change of cell they are not of one cell:
 * - LTE: the identity (0x50) follows the new cell's SIB1 by 0.1 s, the PCI and channel (0x02) by up to 1.5 s, so a reading
 *   in between has the new identity with the old PCI. After 1 handover in 18 no identity comes, and the last cell's stays
 *   with the new PCI, up to 99 s (an Exynos 5400).
 * - NR: the serving cell list (metric 43; 42 on older interfaces) names the new PCI with the last cell's NCI until the phone
 *   has read the new SIB1 (or re-establishes, or goes idle), 2–2.5 s after most handovers.
 * - Looking for a network, the modem records cell after cell while 0x02 still has the PCI of the one it left.
 *
 * So an identity is given only with the PCI and channel it is tied to ([Proof]), else none. What ties them comes before the
 * reading or after it, so this works in order: each message, then the readings after it. Live and replay alike
 * (com.efira.app.modem.log.ModemSession); the log keeps the modem's records as they came.
 *
 * Android's own readings of such a modem (no root; [android]) have the same fault: the last cell's identity can stay
 * with the new PCI for up to 30 s. With no SIB1 to name the new cell, an identity is shown only with the PCI it came
 * with ([fromAndroid]).
 */
class SdmIdentity(
    /** The phone's modem is a Shannon ([ShannonSource.likely]): Android's readings ([SourceKind.ANDROID], [SourceKind.SHIZUKU]) are checked too. */
    private val android: Boolean = false,
) {
    /** The identity of a primary cell; nulls while it is not known. */
    data class Identity(val cellId: Long?, val tac: Int?)

    /** What ties an identity to the PCI and channel the phone is on, the weakest first. */
    private enum class Proof {
        NONE,
        /** Its SIB1 was read just before the phone was here. */
        READ,
        /** The modem recorded it after the phone came, and the phone stayed. */
        RECORDED_HERE,
        /** The modem read and recorded it just before the phone was here. */
        RECORDED,
        /** It was this cell's before. */
        KNOWN,
        /** A handover command named the cell and the SIB1 after it the identity; or the modem's NR list names both. */
        NAMED,
    }

    /** A cell as the phone is on it: the PCI and the downlink channel (NR: the SSB's). */
    private data class Radio(val rat: Rat, val pci: Int, val arfcn: Int)

    /**
     * A cell the modem read the identity of, at [first] and perhaps again. [pci] and [arfcn]: the cell a handover command
     * had sent the phone to just before; until its SIB1 comes it has no [id].
     */
    private class Heard(val first: Long, val rat: Rat, var pci: Int? = null, val arfcn: Int? = null) {
        var id: Long? = null
        var tac: Int? = null
        var networks: Set<Int> = emptySet()
        var band: Int? = null
        /** When the identity came, and when last. */
        var namedAt = 0L
        var last = first
        /** When the modem recorded it as its own (0x50), not only read it. */
        var recordedAt: Long? = null
        /** The cell it was found to be. */
        var owner: Radio? = null

        fun isOf(network: Int?) = network == null || networks.isEmpty() || network in networks

        fun isNamed(radio: Radio) = rat == radio.rat && pci == radio.pci && (arfcn == null || arfcn == radio.arfcn)

        /** Could be the cell of [stay]: its technology, band and [network]. */
        fun fits(stay: Stay, network: Int?) = rat == stay.radio.rat && isOf(network) && (band == null || stay.bands.isEmpty() || band in stay.bands)
    }

    /** The phone on one PCI and channel, from the modem's first record of it ([from]) to the last ([seen]). */
    private class Stay(
        val radio: Radio,
        val from: Long,
        /** What was heard before then is not of this cell. */
        val after: Long,
        /** The first stay of a session, or after a pause: the modem then says once more what it has. */
        val opening: Boolean,
    ) {
        var seen = from
        var own: Heard? = null
        var proof = Proof.NONE

        /** Bands a SIB1 on this channel may name. */
        val bands: List<Int> = if (radio.rat == Rat.LTE) lteBandsForEarfcn(radio.arfcn) else nrBandsForArfcn(radio.arfcn.toLong())
    }

    private class Known(val heard: Heard, var seen: Long)

    private class Sim {
        val heard = ArrayList<Heard>()
        var stay: Stay? = null
        /** The last reading before the first one, or before a pause in the readings. */
        var pausedAt = Long.MIN_VALUE
        /** The network the modem names with the cell, and since when without a break: in a search they follow one another. */
        var network: Int? = null
        var networkFrom = 0L
        /** The modem's last LTE record (0x50): when it came, ECI, TAC and network. */
        var recordAt = Long.MIN_VALUE
        var record: Triple<Long, Int, Int>? = null
        /** The NCI of the modem's NR list, and the cell it first came with. */
        var listed: Pair<Long, Radio>? = null
        /** Cells known for sure, by identity and by radio. */
        val homes = HashMap<Long, Radio>()
        val known = HashMap<Radio, Known>()
    }

    private val sims = HashMap<Int, Sim>()
    private var readAt = Long.MIN_VALUE
    private var last: Map<Int, Identity> = emptyMap()

    private fun sim(slot: Int) = sims.getOrPut(slot) { Sim() }

    /** Takes the next message, in the session's order, with its facts. */
    fun on(message: L3Message) {
        if (!heeds(message)) return
        val sim = sim(message.sim - 1)
        if (message.name.endsWith(REESTABLISHMENT)) {
            // The phone has chosen a cell itself: the SIB1 it has just read is that one's, not the commanded cell's.
            sim.heard.lastOrNull { it.pci != null && it.id != null && message.at - it.namedAt in 0..CHOSEN_MS }?.pci = null
            return
        }
        for (fact in message.facts) {
            if (fact.kind != FactKind.CELL && fact.kind != FactKind.HANDOVER) continue
            for (cell in fact.cells) when {
                cell.rat != Rat.LTE && cell.rat != Rat.NR -> Unit
                fact.kind == FactKind.HANDOVER -> if (cell.code >= 0) sim.add(Heard(message.at, cell.rat, cell.code, cell.channel.takeIf { it > 0 }))
                cell.id >= 0 -> sim.name(message.at, cell.rat, cell.id, cell.area.takeIf { it >= 0 }, cell.networks, cell.band.takeIf { it > 0 }, recorded = false)
            }
        }
    }

    private fun Sim.add(new: Heard): Heard {
        var at = heard.size
        while (at > 0 && heard[at - 1].first > new.first) at--
        heard.add(at, new)
        if (heard.size > MOST) heard.removeAt(0)
        return new
    }

    /** An identity came at [at]: the last one again, that of the cell a command has just named, or of a cell not known yet. */
    private fun Sim.name(at: Long, rat: Rat, id: Long, tac: Int?, networks: Set<Int>, band: Int?, recorded: Boolean) {
        val last = heard.lastOrNull { it.rat == rat && it.first <= at }
        val into = when {
            last?.id == id -> last
            last != null && last.id == null && at - last.first <= ANSWER_MS -> {
                // The cell being left, read once more as the command came.
                val here = stay
                if (here != null && here.own?.id == id && !last.isNamed(here.radio)) return
                last
            }
            else -> add(Heard(at, rat)).also { it.owner = homes[id] }
        }
        if (into.id == null) into.namedAt = at
        into.id = id
        into.last = maxOf(into.last, at)
        if (recorded) into.recordedAt = at
        if (tac != null) into.tac = tac
        if (!into.networks.containsAll(networks)) into.networks += networks
        // The record has the band the phone uses, a SIB1 the cell's own.
        if (band != null && (into.band == null || !recorded)) into.band = band
    }

    /** The identities of [reading]'s primary cells (the next in order) that differ from those it has, by slot. */
    fun of(reading: Reading.Cells): Map<Int, Identity> {
        val raw = reading.sdm
        val source = reading.snapshot.source
        if (raw == null) return if (android && (source == SourceKind.ANDROID || source == SourceKind.SHIZUKU)) kept(fromAndroid(reading)) else emptyMap()
        if (readAt != Long.MIN_VALUE && raw.at - readAt > PAUSE_MS) {
            for (sim in sims.values) {
                sim.stay = null
                sim.pausedAt = readAt
            }
        }
        readAt = raw.at
        var out: HashMap<Int, Identity>? = null
        for (sim in reading.snapshot.sims) {
            val state = sim(sim.slot)
            val records = raw.sims.firstOrNull { it.slot == sim.slot }
            records?.let(SdmDecode::lteRecord)?.let { state.recorded(it, raw.at - it.ageMs) }
            val cell = sim.primary?.takeIf { (it.rat == Rat.LTE || it.rat == Rat.NR) && it.pci != null && it.arfcn != null } ?: continue
            val own = state.own(cell, raw.at - (records?.let { SdmDecode.cellAge(it, cell.rat) } ?: 0), searching = records != null && cell.rat == Rat.LTE && SdmDecode.searching(records))
            if (own?.id != cell.cellId || own?.tac != cell.tac) out = (out ?: HashMap(2)).apply { put(sim.slot, Identity(own?.id, own?.tac)) }
        }
        return kept(out.orEmpty())
    }

    /** One object for a run of readings: the session keeps it for each. */
    private fun kept(now: Map<Int, Identity>): Map<Int, Identity> {
        if (now != last) last = now
        return last
    }

    /** An identity Android gives, the PCI and channel it is taken to be of, and since when Android gives it. */
    private class Told(val id: Long, var radio: Radio, val since: Long) {
        /** Another PCI and channel Android gives it with, and since when. */
        var other: Radio? = null
        var otherSince = 0L
    }

    /** By slot. */
    private val told = HashMap<Int, Told>()

    /**
     * Android's readings: an identity is of the PCI and channel it first came with. With another it is the last cell's
     * and not shown, but where it came at most [AHEAD_MS] before them (Android may give the next cell's identity a
     * reading early, up to 2 s) or has stayed with them [OWN_AFTER_MS] (the network gave the cell another PCI).
     */
    private fun fromAndroid(reading: Reading.Cells): Map<Int, Identity> {
        var out: HashMap<Int, Identity>? = null
        val at = reading.snapshot.takenAt
        for (sim in reading.snapshot.sims) {
            val cell = sim.primary ?: continue
            val id = cell.cellId ?: continue
            if (cell.rat != Rat.LTE && cell.rat != Rat.NR) continue
            val radio = Radio(cell.rat, cell.pci ?: continue, cell.arfcn ?: continue)
            var told = this.told[sim.slot]
            if (told == null || told.id != id || told.radio.rat != radio.rat) told = Told(id, radio, at).also { this.told[sim.slot] = it }
            if (told.radio != radio) {
                if (told.other != radio) {
                    told.other = radio
                    told.otherSince = at
                }
                if (at - told.since <= AHEAD_MS || at - told.otherSince >= OWN_AFTER_MS) told.radio = radio
            }
            if (told.radio == radio) told.other = null else out = (out ?: HashMap(2)).apply { put(sim.slot, Identity(null, null)) }
        }
        return out.orEmpty()
    }

    private fun Sim.recorded(record: SdmDecode.LteRecord, at: Long) {
        val content = Triple(record.eci, record.tac, record.network)
        if (content == this.record && at - recordAt <= SAME_RECORD_MS) return
        this.record = content
        recordAt = at
        name(at, Rat.LTE, record.eci, record.tac, setOf(record.network), record.band, recorded = true)
    }

    /** Whose identity [cell] has, as the modem reported it at [at]; null while not known. */
    private fun Sim.own(cell: RadioCell, at: Long, searching: Boolean): Heard? {
        val radio = Radio(cell.rat, cell.pci!!, cell.arfcn!!)
        val named = FileCellIndex.networkOf(cell.mcc, cell.mnc)
        if (named != network) {
            network = named
            networkFrom = at
        }
        val steady = at - networkFrom >= STEADY_MS
        var here = stay
        if (here == null || here.radio != radio || at - here.seen > SAME_CELL_MS) {
            val after = if (here == null) pausedAt else if (at - here.seen < GAP_MS) here.seen - LEAD_MS else at - GAP_LEAD_MS
            here = Stay(radio, at, after, opening = here == null)
            stay = here
        }
        here.seen = maxOf(here.seen, at)
        if (cell.rat == Rat.NR && cell.cellId != null) {
            if (listed?.first != cell.cellId) listed = cell.cellId to radio
            if (listed?.second == radio) {
                if (here.own?.id != cell.cellId || here.proof != Proof.NAMED) {
                    here.own = Heard(at, Rat.NR, radio.pci, radio.arfcn).also {
                        it.id = cell.cellId
                        it.networks = setOfNotNull(named)
                    }
                    here.proof = Proof.NAMED
                }
                return here.own!!.also {
                    it.tac = cell.tac
                    settle(here, steady)
                }
            }
        }
        // An LTE cell the modem names no network with is one it looks at, or has lost.
        if (cell.rat == Rat.LTE && named == null) return null
        if (here.own?.isOf(named) == false && (here.proof < Proof.KNOWN || steady)) {
            here.own = null
            here.proof = Proof.NONE
        }
        find(here, named, searching, steady)
        val own = here.own ?: return null
        if (!own.isOf(named) && !(steady && here.proof == Proof.NAMED)) return null
        settle(here, steady)
        return own
    }

    /** Looks for what ties an identity to the cell of [here] better than what it has. */
    private fun Sim.find(here: Stay, network: Int?, searching: Boolean, steady: Boolean) {
        val radio = here.radio
        // One PCI and channel is one operator's. With another network, for a moment, the PCI is that of the cell left.
        val held = here.own ?: known[radio]?.takeIf { here.from - it.seen <= SAME_OPERATOR_MS }?.heard
        val foreign = held != null && !held.isOf(network) && !steady
        if (!searching) for (it in heard) {
            if (it.id == null || it.last < here.after || it === here.own || foreign && it.id != held?.id && !it.isNamed(radio)) continue
            val recordedAt = it.recordedAt
            val before = it.first <= here.from + SLACK_MS || here.opening && (recordedAt != null || it.first <= here.from + SETTLE_MS)
            val proof = when {
                it.pci != null -> if (it.isNamed(radio)) Proof.NAMED else Proof.NONE
                !it.fits(here, network) -> Proof.NONE
                it.owner != null && it.owner != radio -> Proof.NONE
                homes[it.id] == radio -> Proof.KNOWN
                before -> if (recordedAt != null) Proof.RECORDED else Proof.READ
                // A SIB1 alone, read later, may be any cell's: in idle the phone reads its neighbours' too.
                recordedAt != null && recordedAt > here.from && here.seen - recordedAt >= SETTLE_MS -> Proof.RECORDED_HERE
                else -> Proof.NONE
            }
            // Of two as good the later; those the modem kept from before the log may all have one time.
            val now = here.own
            if (proof > here.proof || proof == here.proof && proof != Proof.NONE && proof != Proof.RECORDED_HERE && now != null && it.first >= now.first) {
                here.own = it
                here.proof = proof
            }
        }
        if (here.proof == Proof.READ && here.own?.recordedAt != null) here.proof = Proof.RECORDED
        if (here.proof >= Proof.KNOWN) return
        // Back on a cell: within a minute, or while the modem's record is still that cell's.
        val known = known[radio]?.takeIf { it.heard.isOf(network) } ?: return
        if (here.from - known.seen <= SAME_CELL_MS || radio.rat == Rat.LTE && known.heard.id == record?.first) {
            here.own = known.heard
            here.proof = Proof.KNOWN
        }
    }

    /** The identity [here] has is this cell's from now on, and no other's. */
    private fun Sim.settle(here: Stay, steady: Boolean) {
        val own = here.own ?: return
        // Passing from one cell to another the modem may have the PCI of a third in one record.
        if (here.proof != Proof.NAMED && here.seen == here.from) return
        own.owner = here.radio
        if (here.proof < Proof.RECORDED_HERE || here.proof != Proof.NAMED && !steady) return
        homes[own.id ?: return] = here.radio
        val before = known[here.radio]
        if (before?.heard === own) before.seen = here.seen else known[here.radio] = Known(own, here.seen)
    }

    companion object {
        private const val REESTABLISHMENT = "Reestablishment Request"

        /** LTE's and NR's SIB1 and handover commands. */
        private val NAMING = setOf("System Information Block Type 1", "SIB1", "RRC Connection Reconfiguration", "RRC Reconfiguration", "Mobility From NR Command")

        /** Whether [on] takes anything from [message], so that it needs its facts. */
        fun heeds(message: L3Message): Boolean = SdmRaw.isSignal(message.log) && (message.name in NAMING || message.name.endsWith(REESTABLISHMENT))

        /** Of each SIM; a search reads a hundred cells a minute, a change of cell needs the last few. */
        private const val MOST = 64

        /** A SIB1 this soon after a handover command is the commanded cell's (181 handovers: half within 0.1 s, the last 1.2 s). */
        private const val ANSWER_MS = 1_500L

        /** A re-establishment is asked for at once on the SIB1 of the cell chosen. */
        private const val CHOSEN_MS = 1_000L

        /** How long before the last record of the old PCI the new cell's SIB1 may come. */
        private const val LEAD_MS = 1_500L

        /** With no record of the old PCI so near (the phone was on NR), counted from the first of the new one. */
        private const val GAP_MS = 5_000L
        private const val GAP_LEAD_MS = 3_000L

        /** Times of records are those of the reading less their age, a few tens of ms off. */
        private const val SLACK_MS = 200L
        private const val SETTLE_MS = 2_000L

        /** The same record in two readings, by its time; a later one was sent again. */
        private const val SAME_RECORD_MS = 300L

        /** A PCI on a channel is the same cell this long: they repeat 4 km apart and more. */
        private const val SAME_CELL_MS = 60_000L
        private const val SAME_OPERATOR_MS = 600_000L

        /** In a search no network is named longer (1–4 s each). */
        private const val STEADY_MS = 5_000L

        /** Without readings for this long the modem has started its records anew. */
        private const val PAUSE_MS = 10_000L

        /** [fromAndroid]: with 3 s, a right identity was hidden for 18 s; with 5 s none. */
        private const val AHEAD_MS = 5_000L

        /** [fromAndroid]: longer than the last cell's identity was seen to stay, 99 s (from the modem's own records). */
        private const val OWN_AFTER_MS = 120_000L

        /** [reading] with [identities] for the primary cells of their slots. */
        fun with(reading: Reading.Cells, identities: Map<Int, Identity>): Reading.Cells {
            if (identities.isEmpty()) return reading
            val sims = reading.snapshot.sims.map { sim ->
                val own = identities[sim.slot]
                val primary = sim.primary
                if (own == null || primary == null) sim
                else sim.copy(cells = sim.cells.map { if (it === primary) it.copy(cellId = own.cellId, tac = own.tac) else it })
            }
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims))
        }
    }
}
