package com.efira.app.ui.modem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import com.efira.app.EfiraApp
import com.efira.app.core.CaLayout
import com.efira.app.core.SccColors
import com.efira.app.core.CellIdFormat
import com.efira.app.core.CellsHead
import com.efira.app.core.HighlightPlace
import com.efira.app.core.Highlights
import com.efira.app.modem.RadioCell
import com.efira.app.core.NamesSide
import com.efira.app.core.ChartLine
import com.efira.app.core.ListOrder
import com.efira.app.core.MessagePane
import com.efira.app.core.NumberFormat
import com.efira.app.core.PciFormat
import com.efira.app.core.SimScoped
import com.efira.app.modem.Rat

/**
 * Formats for the TAC, the WCDMA and GSM LAC, and LTE, WCDMA and GSM cell IDs, alongside [LocalPciFormat] and
 * [LocalNciShow].
 */
@Immutable
internal data class IdFormats(
    val tac: NumberFormat = NumberFormat.DECIMAL,
    val lteCell: CellIdFormat = CellIdFormat.SPLIT,
    val wcdmaLac: NumberFormat = NumberFormat.DECIMAL,
    val wcdmaCell: CellIdFormat = CellIdFormat.SPLIT,
    val gsmLac: NumberFormat = NumberFormat.DECIMAL,
    val gsmCell: NumberFormat = NumberFormat.DECIMAL,
) {
    /** The area code's name per RAT: TAC (LTE, NR), NID (CDMA, 1xEV), LAC (WCDMA, GSM). */
    fun areaLabel(rat: Rat): String = when (rat) {
        Rat.LTE, Rat.NR -> "TAC"
        Rat.CDMA, Rat.EVDO -> "NID"
        else -> "LAC"
    }

    /** The cell's TAC (NR shares LTE's format), LAC, or NID, in its RAT's format. */
    fun area(rat: Rat, value: Int): String = when (rat) {
        Rat.LTE, Rat.NR -> tac
        Rat.WCDMA -> wcdmaLac
        Rat.GSM, Rat.CDMA, Rat.EVDO -> gsmLac
    }.write(value.toLong())

    /** The label for an LTE, WCDMA, CDMA or GSM cell ID (NR's: [NciShow.title]). */
    fun cellLabel(rat: Rat): String = when (rat) {
        Rat.LTE -> if (lteCell.split) "eNB / Cell" else "Cell ID"
        Rat.WCDMA -> if (wcdmaCell.split) "RNC / Cell" else "CID"
        Rat.CDMA, Rat.EVDO -> "BID"
        else -> "CID"
    }

    /** An LTE (ECI), UTRAN (UC-Id), CDMA (BID) or GSM (CI) cell ID in its format; NR's goes by [NciShow]. */
    fun cell(rat: Rat, id: Long): String = when (rat) {
        Rat.LTE -> lteCell.write(id, LTE_CELL_BITS)
        Rat.WCDMA -> wcdmaCell.write(id, WCDMA_CELL_BITS)
        else -> gsmCell.write(id)
    }

    /** The whole ID in its format's base, for use next to the eNB/cell split. */
    fun whole(rat: Rat, id: Long): String = when (rat) {
        Rat.LTE -> (if (lteCell.hex) CellIdFormat.HEX else CellIdFormat.DECIMAL).write(id, LTE_CELL_BITS)
        Rat.WCDMA -> (if (wcdmaCell.hex) CellIdFormat.HEX else CellIdFormat.DECIMAL).write(id, WCDMA_CELL_BITS)
        else -> gsmCell.write(id)
    }

    /** An LTE ECI split into eNB and cell, in the format's base. */
    fun lteSplit(eci: Long): String = (if (lteCell.hex) CellIdFormat.SPLIT_HEX else CellIdFormat.SPLIT).write(eci, LTE_CELL_BITS)

    companion object {
        /** The cell's own bits: the last 8 of an ECI (TS 36.300), the last 16 of a UC-Id (the C-Id, TS 25.401). */
        const val LTE_CELL_BITS = 8
        const val WCDMA_CELL_BITS = 16
    }
}

/** Provided to the serving panel and the pages with their size (ModemSized), like [LocalPciFormat]. */
internal val LocalIdFormats = staticCompositionLocalOf { IdFormats() }

/** CA Matrix DL carrier layout (LTE and NR), provided with the pages' size (ModemSized). */
internal val LocalCaLayout = staticCompositionLocalOf { CaLayout.ONE_BLOCK }

/** Where pages put value names (MatrixNamesPage), provided with the pages' size (ModemSized). */
internal val LocalNamesSide = staticCompositionLocalOf { NamesSide.VALUES }

/** SCell colouring ([carrierInk]), provided with the pages' size (ModemSized). */
internal val LocalSccInk = staticCompositionLocalOf { SccColors() }

/**
 * Display settings resolved for one SIM: its own where set, else the all-SIM ones. Provided to the serving panel and
 * the pages with their size (ModemSized).
 */
@Immutable
internal data class ModemCustom(
    val nci: NciShow,
    val pci: PciFormat,
    val ids: IdFormats,
    val namesSide: NamesSide,
    /** Compact page rows ([LocalRowAir]). */
    val densePages: Boolean,
    /** The title names what IMS voice is registered over after the network. */
    val titleVoice: Boolean,
    val cellsHead: CellsHead,
    val caLayout: CaLayout,
    val sccInk: SccColors,
    val highlights: Highlights,
    /** Where the highlights show. */
    val highlightPlaces: Set<HighlightPlace>,
    val rows: TableRows,
    val chart: ChartLook,
    val listOrder: ListOrder,
    /** The signalling list shows each message's meaning under its name. */
    val signallingHints: Boolean,
    /** Signalling messages open with the log header above their fields. */
    val signallingHeaders: Boolean,
    /** In a log, closing a signalling message seeks the page to its moment. */
    val signallingFollow: Boolean,
    /** Initial pane of a signalling message: overview or fields. */
    val messagePane: MessagePane,
    val legends: Legends,
)

/** Metres per LTE timing advance unit in the shown readings (SourceKind.taStepM). */
internal val LocalTaStepM = staticCompositionLocalOf { RadioCell.LTE_TA_STEP_M }

/** Display settings for the SIM in [slot] (from 0); null for the all-SIM ones. */
@Composable
internal fun rememberModemCustom(services: EfiraApp.Services, slot: Int?): ModemCustom {
    // Observed as one: the modem page reads this on every reading, and a collector per setting (all-SIM and per-SIM,
    // some seventy) costs a large share of composition. Any change recomputes the whole.
    val watched = remember(services, slot) {
        val read = LinkedHashSet<StateFlow<*>>()
        val now = modemCustomOf(services, slot, read)
        now to combine(read.toList()) { modemCustomOf(services, slot, null) }.distinctUntilChanged()
    }
    return watched.second.collectAsStateWithLifecycle(watched.first).value
}

/**
 * [rememberModemCustom]'s settings as they stand, computed like [rememberNciShow], [rememberIdFormats],
 * [rememberLegends] and [collect]; every state read goes into [read] (to be observed).
 */
private fun modemCustomOf(services: EfiraApp.Services, slot: Int?, read: MutableSet<StateFlow<*>>?): ModemCustom {
    val settings = services.settings
    val sim = slot?.takeIf { it == 0 || it == 1 }
    fun <T> SimScoped<T>.now(): T {
        read?.add(all.state)
        val mine = sim?.let { own(it).state.also { state -> read?.add(state) }.value }
        return mine ?: all.state.value
    }
    val learned = services.modem.gnbLengths.state.also { read?.add(it) }.value
    val legends = settings.modemLegends
    read?.add(legends.all.state)
    val ownLegends = sim?.let { legends.own(it).state.also { state -> read?.add(state) }.value }
    return ModemCustom(
        nci = NciShow(settings.nrCellIdFormat.now(), settings.gnbLength.now(), learned),
        pci = settings.pciFormat.now(),
        ids = IdFormats(
            tac = settings.tacFormat.now(),
            lteCell = settings.lteCellIdFormat.now(),
            wcdmaLac = settings.wcdmaLacFormat.now(),
            wcdmaCell = settings.wcdmaCellIdFormat.now(),
            gsmLac = settings.gsmLacFormat.now(),
            gsmCell = settings.gsmCellIdFormat.now(),
        ),
        namesSide = settings.modemNamesSide.now(),
        densePages = settings.modemDensePages.now(),
        titleVoice = settings.modemTitleVoice.now(),
        cellsHead = settings.modemCellsHead.now(),
        caLayout = settings.modemCaLayout.now(),
        sccInk = settings.modemSccInk.now(),
        highlights = settings.modemHighlights.now(),
        highlightPlaces = HighlightPlace.entries.filterTo(HashSet()) { settings.highlightPlace(it).now() },
        rows = TableRows(settings.modemRowsNrNsa.now(), settings.modemRowsNrSa.now(), settings.modemRowsLte.now(), settings.modemRowsOlder.now(), settings.modemDenseRows.now(), settings.modemServingShade.now(), settings.modemSameCellBeams.now()),
        chart = ChartLook(settings.modemChartLine.now() == ChartLine.STEPS, settings.modemChartFill.now()),
        listOrder = settings.modemListOrder.now(),
        signallingHints = settings.modemSignallingHints.now(),
        signallingHeaders = settings.modemSignallingHeaders.now(),
        signallingFollow = settings.modemSignallingFollow.now(),
        messagePane = settings.modemMessagePane.now(),
        legends = Legends.parse(legends.all.state.value).under(ownLegends?.let(Legends::parse)),
    )
}

@Composable
internal fun rememberIdFormats(services: EfiraApp.Services, slot: Int?): IdFormats {
    val settings = services.settings
    return IdFormats(
        tac = settings.tacFormat.collect(slot),
        lteCell = settings.lteCellIdFormat.collect(slot),
        wcdmaLac = settings.wcdmaLacFormat.collect(slot),
        wcdmaCell = settings.wcdmaCellIdFormat.collect(slot),
        gsmLac = settings.gsmLacFormat.collect(slot),
        gsmCell = settings.gsmCellIdFormat.collect(slot),
    )
}

/** The setting for the SIM in [slot], observed: its own value, else the all-SIM one; null [slot] for all SIMs. */
@Composable
internal fun <T> SimScoped<T>.collect(slot: Int?): T {
    val all by all.state.collectAsStateWithLifecycle()
    val first by own(0).state.collectAsStateWithLifecycle()
    val second by own(1).state.collectAsStateWithLifecycle()
    return when (slot) {
        0 -> first
        1 -> second
        else -> null
    } ?: all
}

/** The own legends ([SimScoped.own]) of the SIM in [slot] over the all-SIM ones. */
@Composable
internal fun rememberLegends(services: EfiraApp.Services, slot: Int?): Legends {
    val stored = services.settings.modemLegends
    val all by stored.all.state.collectAsStateWithLifecycle()
    val first by stored.own(0).state.collectAsStateWithLifecycle()
    val second by stored.own(1).state.collectAsStateWithLifecycle()
    val own = when (slot) {
        0 -> first
        1 -> second
        else -> null
    }
    return remember(all, own) { Legends.parse(all).under(own?.let(Legends::parse)) }
}
