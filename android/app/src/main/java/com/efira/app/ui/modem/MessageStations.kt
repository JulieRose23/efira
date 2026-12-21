package com.efira.app.ui.modem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.core.CellTech
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.FileMatch
import com.efira.app.modem.LatLon
import com.efira.app.modem.Rat
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.asn1.NamedCell
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import java.util.concurrent.ConcurrentHashMap

/**
 * Stations of the cells that signalling names, from the cell files. A message has a channel and a PCI at most; the
 * session has the network and the place the phone was at then, and the nearest such cell is the one. Safe to use from
 * several threads.
 */
internal class MessageStations(private val session: ModemSession, private val slot: Int, private val files: FileCellIndex) {
    /** The file's cell for [cell], named at [at]. Its distance is the phone's, null without a fix. */
    fun of(cell: NamedCell, at: Long): FileMatch? {
        val own = session.servedAt(slot, at)
        val place = TrackCsv.placeAt(session.placesUpTo(), at)
        // A cell the phone was on then, or is within a minute of it, has its identity known.
        val serving = if (cell.id < 0 && cell.code >= 0) session.servedAs(slot, at, cell.rat, cell.channel, cell.code) else null
        // Past a handover the serving cell has no identity for a moment: the one before is near enough to look from.
        val near = place ?: listOf(at, at - MOVED_MS).firstNotNullOfOrNull { session.servedAt(slot, it)?.let(::siteOf) }
        val match = when {
            serving != null -> files.resolve(serving, null, place ?: siteOf(serving) ?: near)
            cell.id >= 0 -> files.resolve(cell, networkOf(own), place)
            // Channel and code repeat across a country: they mean nothing without a place.
            else -> files.resolve(cell, networkOf(own), near ?: return null)
        }
        return if (place == null) match?.unplaced() else match
    }

    /** The cell [message] was sent on, as its log has it; null where that has none. */
    fun of(message: L3Message): FileMatch? {
        val rat = when (message.layer) {
            L3Layer.LTE_RRC -> Rat.LTE
            L3Layer.NR_RRC -> Rat.NR
            L3Layer.UMTS_RRC -> Rat.WCDMA
            else -> return null
        }
        return of(NamedCell(rat, message.arfcn ?: return null, message.pci ?: return null), message.at)
    }

    /** The stations of [fact]'s cells, in their order; with [written] only of those its text names. */
    fun of(fact: MessageFact, at: Long, written: Boolean = false): List<FileMatch?> =
        fact.cells.map { cell -> if (written && !isWritten(cell, fact)) null else of(cell, at) }

    private val words = ConcurrentHashMap<L3Message, String>()

    /** What the list's search finds [message] by: the stations of its cells and their sites' names. Kept. */
    fun wordsOf(message: L3Message): String {
        if (message.facts.all { it.cells.isEmpty() }) return ""
        return words.getOrPut(message) {
            message.facts.flatMap { it.cells }.mapNotNull { of(it, message.at) }.joinToString(" ") { "${stationLabel(it)} ${it.site.name}" }
        }
    }

    private fun networkOf(own: com.efira.app.modem.RadioCell?): Int? = own?.let { FileCellIndex.networkOf(it.mcc, it.mnc) }

    private fun siteOf(serving: com.efira.app.modem.RadioCell): LatLon? = files.resolve(serving, null, null)?.site?.let { LatLon(it.lat, it.lon) }

    private fun FileMatch.unplaced(): FileMatch = FileMatch(fileId, fileName, siteIndex, site, cell, null, exact, ambiguous)

    private companion object {
        const val MOVED_MS = 2_000L
    }
}

/** Stations for the messages of the SIM in [slot]; null without cell files, and for an anonymous log, whose cells are made up. */
@Composable
internal fun rememberMessageStations(services: EfiraApp.Services, session: ModemSession?, slot: Int): MessageStations? {
    val files by services.cellFiles.index.collectAsStateWithLifecycle()
    return remember(session, slot, files) {
        if (session == null || session.meta.anonymous || files.isEmpty) null else MessageStations(session, slot, files)
    }
}

/** A file's cell by its node and number, "eNB 13321/1"; the site's name where the file has no node. "?" as in the cell table. */
internal fun stationLabel(match: FileMatch): String = (nodeLabel(match) ?: match.site.name) + if (match.ambiguous) " ?" else ""

internal fun nodeLabel(match: FileMatch): String? {
    val cell = match.cell
    val number = cell.cell.takeIf { it >= 0 }
    val node = cell.node.takeIf { it >= 0 }
    return when {
        cell.tech == CellTech.GSM -> number?.let { "CI $it" }
        node == null -> null
        else -> "${if (cell.tech == CellTech.LTE) "eNB" else if (cell.tech == CellTech.NR) "gNB" else "RNC"} $node${number?.let { "/$it" }.orEmpty()}"
    }
}

/** [text], the fact's, with the cells' [labels] after their names: "Handover → B7 · PCI 245 (eNB 13321/1)". */
internal fun withStations(text: String, fact: MessageFact, labels: List<String?>): String {
    var out = text
    // The cells come in the order the text names them, each past the one before: two may have the same PCI.
    var from = 0
    fact.cells.forEachIndexed { index, cell ->
        val end = cell.named?.let { wordEnd(out, it, from) } ?: return@forEachIndexed
        val label = labels.getOrNull(index)?.let { " ($it)" }.orEmpty()
        out = out.substring(0, end) + label + out.substring(end)
        from = end + label.length
    }
    return out
}

private fun isWritten(cell: NamedCell, fact: MessageFact): Boolean = cell.named?.let { name -> fact.args.any { wordEnd(it, name, 0) != null } } == true

/** Where [name] ends in [text] from [from] on, as a whole word: PCI 42 is not in "PCI 429". */
private fun wordEnd(text: String, name: String, from: Int): Int? {
    var at = text.indexOf(name, from)
    while (at >= 0) {
        val end = at + name.length
        if (text.getOrNull(end)?.isDigit() != true && text.getOrNull(at - 1)?.isLetter() != true) return end
        at = text.indexOf(name, end)
    }
    return null
}
