package com.efira.app.ui.modem

import com.efira.app.modem.CallLink
import com.efira.app.modem.CellRole
import com.efira.app.modem.ImsVoice
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.qc.DiagStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Page order: a mode's pages in the saved order, else the default. */
class PageOrderTest {
    private val lte = defaultPages(SourceKind.QUALCOMM, PageSet.LTE)

    @Test
    fun stockOrderWithoutAnySaved() {
        assertEquals(lte, ordered(lte, null))
        assertEquals(ModemPage.GRAPH, lte.first())
        assertEquals(ModemPage.EVENTS, lte.last())
    }

    @Test
    fun savedOrderIsKept() {
        val mine = listOf(ModemPage.SIGNALLING) + (lte - ModemPage.SIGNALLING)
        assertEquals(mine, ordered(lte, mine))
    }

    @Test
    fun aPageTheOrderLacksComesAfterTheOneBeforeItByDefault() {
        // Saved before DEDICATED existed: it goes right after CONFIG, as in the default.
        val mine = listOf(ModemPage.SIGNALLING) + (lte - ModemPage.SIGNALLING - ModemPage.DEDICATED)
        val result = ordered(lte, mine)
        assertEquals(lte.size, result.size)
        assertEquals(result.indexOf(ModemPage.CONFIG) + 1, result.indexOf(ModemPage.DEDICATED))
        // A missing first default page goes first.
        assertEquals(ModemPage.GRAPH, ordered(lte, lte - ModemPage.GRAPH).first())
    }

    @Test
    fun besideNrTheLteUplinkComesBeforeNrs() {
        val nsa = defaultPages(SourceKind.QUALCOMM, PageSet.NSA)
        // CA_DOWN, then LTE_UP, then CA_UP.
        assertEquals(nsa.indexOf(ModemPage.CA_DOWN) + 1, nsa.indexOf(ModemPage.LTE_UP))
        assertEquals(nsa.indexOf(ModemPage.LTE_UP) + 1, nsa.indexOf(ModemPage.CA_UP))
        assertFalse(ModemPage.LTE_UP in lte)
        assertEquals("LTE CA Matrix UL", pageTitle(ModemPage.LTE_UP, PageSet.NSA, SourceKind.QUALCOMM))
        // An NSA order saved before LTE_UP existed: it goes right after CA_DOWN, as in the default.
        val mine = listOf(ModemPage.SIGNALLING) + (nsa - ModemPage.SIGNALLING - ModemPage.LTE_UP)
        val result = ordered(nsa, mine)
        assertEquals(nsa.size, result.size)
        assertEquals(result.indexOf(ModemPage.CA_DOWN) + 1, result.indexOf(ModemPage.LTE_UP))
    }

    @Test
    fun nrsDownlinkBesideLteKeepsItsPlaceInSavedOrders() {
        val nsa = defaultPages(SourceKind.QUALCOMM, PageSet.NSA)
        assertEquals("NSA CA Matrix DL", pageTitle(ModemPage.NR_DOWN, PageSet.NSA, SourceKind.QUALCOMM))
        assertEquals(nsa.indexOf(ModemPage.CA_UP) + 1, nsa.indexOf(ModemPage.NR_DOWN))
        assertEquals(listOf(ModemPage.NR_DOWN, ModemPage.CELLS), PageOrders.parse("nr-nsa=dual,cells").of(PageSet.NSA))
    }

    @Test
    fun aMatrixIsFollowedIntoAnotherMode() {
        fun pages(set: PageSet) = defaultPages(SourceKind.QUALCOMM, set)
        fun go(page: ModemPage, from: PageSet, to: PageSet) = pageShowing(contentOf(page, from), pages(to), to)
        // The same matrix, NR's or LTE's.
        assertEquals(ModemPage.CA_DOWN, go(ModemPage.NR_DOWN, PageSet.NSA, PageSet.SA))
        assertEquals(ModemPage.NR_DOWN, go(ModemPage.CA_DOWN, PageSet.SA, PageSet.NSA))
        assertEquals(ModemPage.CA_DOWN, go(ModemPage.CA_DOWN, PageSet.NSA, PageSet.LTE))
        assertEquals(ModemPage.CA_DOWN, go(ModemPage.CA_DOWN, PageSet.LTE, PageSet.NSA))
        assertEquals(ModemPage.CA_UP, go(ModemPage.CA_UP, PageSet.NSA, PageSet.SA))
        assertEquals(ModemPage.CA_UP, go(ModemPage.LTE_UP, PageSet.NSA, PageSet.LTE))
        assertEquals(ModemPage.LTE_UP, go(ModemPage.CA_UP, PageSet.LTE, PageSet.NSA))
        // Without that technology, the other's of the same direction.
        assertEquals(ModemPage.CA_DOWN, go(ModemPage.NR_DOWN, PageSet.NSA, PageSet.LTE))
        assertEquals(ModemPage.CA_UP, go(ModemPage.CA_UP, PageSet.SA, PageSet.LTE))
        assertEquals(ModemPage.CA_DOWN, go(ModemPage.CA_DOWN, PageSet.LTE, PageSet.SA))
        // Other pages are themselves, or have none.
        assertEquals(ModemPage.CONFIG, go(ModemPage.CONFIG, PageSet.NSA, PageSet.GSM))
        assertNull(go(ModemPage.MIMO, PageSet.LTE, PageSet.NSA))
        assertNull(go(ModemPage.NR_DOWN, PageSet.NSA, PageSet.UMTS))
        // The pager's keys: one for each page of a set.
        for (set in PageSet.entries) assertEquals(pages(set).size, pages(set).map { contentOf(it, set) }.distinct().size)
    }

    @Test
    fun wcdmaPagesComeInTheirOrder() {
        val wcdma = defaultPages(SourceKind.SHANNON, PageSet.UMTS)
        assertEquals(
            listOf("WCDMA Cell Graphing", "WCDMA UTRA Sessions", "WCDMA RACH Analysis", "WCDMA Data Metrics", "Cell Table", "WCDMA Dedicated Mode"),
            wcdma.take(6).map { pageTitle(it, PageSet.UMTS, SourceKind.SHANNON) },
        )
        assertEquals(listOf(ModemPage.SIGNALLING, ModemPage.EVENTS), wcdma.takeLast(2))
    }

    @Test
    fun pagesTheModeHasNotAreLeftOut() {
        // An order saved with root, used with MediaTek's L1 without root: no signalling or dedicated mode pages.
        val l1 = defaultPages(SourceKind.SHIZUKU, PageSet.LTE, l1 = true)
        val result = ordered(l1, lte.reversed())
        assertEquals(l1.reversed(), result)
    }

    @Test
    fun pagesTheSourceCannotFillAreLeftOut() {
        val l1 = defaultPages(SourceKind.SHIZUKU, PageSet.LTE, l1 = true)
        val sim = lteSim(DiagStats(1_000L, emptyList(), ratesMeasured = false))
        assertEquals(l1, pagesFor(SourceKind.SHIZUKU, sim, l1 = true, PageOrders.NONE))
        val orders = PageOrders.NONE.with(PageSet.LTE, l1.reversed(), l1)
        val without = setOf(ModemPage.MIMO, ModemPage.SPATIAL)
        assertEquals(l1.reversed() - without, pagesFor(SourceKind.SHIZUKU, sim, l1 = true, orders, without))
    }

    @Test
    fun rowsOfATextScreenComeWithTheirFirstValueAndStay() {
        fun carrier(rank: Int? = null, rx: List<Double?>? = null) = com.efira.app.modem.qc.DiagCarrier(
            slot = 0, earfcn = 1_300, pci = 174, band = 3, bandwidthMhz = 20.0, state = 2, rsrp = -90.0, rsrq = -9.0, sinr = 10.0, transportBlocks = 0, mbps = 0.0, ulMbps = null,
            bler = null, mcs = null, rbs = null, modulation = null, rank = rank, transmissionMode = null, txAntennas = null, rxAntennas = null, rsrpRx = rx,
        )
        val rows = ShownRows()
        val text = lteSim(DiagStats(1_000L, listOf(carrier()), ratesMeasured = false))
        assertFalse(rows.of(text).all)
        assertFalse(rows.of(text).shows("RB", known = false))
        assertTrue(rows.of(text).shows("RB", known = true))
        assertTrue(rows.of(text).shows("RB", known = false))
        assertFalse(rows.of(text).shows("MCS", known = false))
        // By SIM.
        assertFalse(rows.of(lteSim(text.sim.diag, slot = 1)).shows("RB", known = false))
        // Full diagnostics and Android alone: every row.
        assertTrue(rows.of(lteSim(DiagStats(1_000L, listOf(carrier())))).shows("MCS", known = false))
        assertTrue(rows.of(lteSim(null)).all)

        val call = setOf(ModemPage.RACH)
        // Pages: none of a source that counts, none without figures to come.
        assertEquals(call, rows.missing(lteSim(DiagStats(1_000L, listOf(carrier()))), awaited = false))
        assertEquals(call, rows.missing(lteSim(null), awaited = false))
        assertEquals(call + setOf(ModemPage.MIMO, ModemPage.SPATIAL), rows.missing(lteSim(null), awaited = true))
        assertEquals(call + ModemPage.MIMO, rows.missing(lteSim(DiagStats(1_000L, listOf(carrier(rank = 2)), ratesMeasured = false)), awaited = true))
        // Seen once, the page stays while the figures are away.
        assertEquals(call + ModemPage.MIMO, rows.missing(lteSim(null), awaited = true))
        assertEquals(call, rows.missing(lteSim(DiagStats(1_000L, listOf(carrier(rx = listOf(-90.0, -92.0))), ratesMeasured = false)), awaited = true))
        // The call's page is there for the call only.
        val talking = DiagStats(1_000L, listOf(carrier()), ratesMeasured = false, speech = SpeechCodecs("EVS-SWB 24.4", "EVS-SWB 24.4"))
        assertEquals(emptySet<ModemPage>(), rows.missing(lteSim(talking), awaited = true))
        assertEquals(call, rows.missing(lteSim(talking.copy(speech = null)), awaited = true))
    }

    @Test
    fun levelsPerAntennaComeWithTheirFirstValue() {
        fun carrier(slot: Int, rsrp: List<Double?>? = null, rsrq: List<Double?>? = null, sinr: List<Double?>? = null) = com.efira.app.modem.qc.DiagCarrier(
            slot = slot, earfcn = 1_300, pci = 174, band = 3, bandwidthMhz = 20.0, state = 2, rsrp = -90.0, rsrq = -9.0, sinr = 10.0, transportBlocks = 0, mbps = 0.0, ulMbps = null,
            bler = null, mcs = null, rbs = null, modulation = null, rank = null, transmissionMode = null, txAntennas = null, rxAntennas = null,
            rsrpRx = rsrp, rsrqRx = rsrq, sinrRx = sinr,
        )
        val shown = ShownRows()
        fun names(measured: Boolean, vararg carriers: com.efira.app.modem.qc.DiagCarrier): List<String> =
            mimoLevels(carriers.toList(), shown.of(lteSim(DiagStats(1_000L, carriers.toList(), ratesMeasured = measured)))).map { it.first }
        assertEquals(listOf("RSSI", "SINR", "RSRP", "RSRQ"), names(true, carrier(0)))
        assertEquals(emptyList<String>(), names(false, carrier(0)))
        assertEquals(listOf("RSRP"), names(false, carrier(0, rsrp = listOf(-90.0, null), rsrq = listOf(null, null))))
        // Any carrier's value brings the line.
        assertEquals(listOf("RSSI", "RSRP", "RSRQ"), names(false, carrier(0), carrier(1, rsrp = listOf(-90.0, -92.0), rsrq = listOf(-9.0, -10.0))))
        assertEquals(listOf("RSSI", "RSRP", "RSRQ"), names(false, carrier(0)))
    }

    @Test
    fun aReadingWithoutFiguresKeepsTheLastOnesForAMoment() {
        val figures = DiagStats(1_000L, emptyList(), ratesMeasured = false)
        val last = LastFigures()
        assertEquals(figures, last.fill(lteSim(figures), 10_000L).sim.diag)
        assertEquals(figures, last.fill(lteSim(null), 12_000L).sim.diag)
        assertNull(last.fill(lteSim(null, slot = 1), 12_000L).sim.diag)
        assertNull(last.fill(lteSim(null), 14_000L).sim.diag)
        // Another technology now, or a reading of another moment in a log.
        assertNull(last.fill(lteSim(null, rat = Rat.NR), 11_000L).sim.diag)
        assertNull(last.fill(lteSim(null), 1_000L).sim.diag)
    }

    @Test
    fun aCallIsHeldForAMoment() {
        val quiet = DiagStats(1_000L, emptyList(), ratesMeasured = false)
        val codecs = SpeechCodecs("EVS-SWB 24.4", "EVS-SWB 13.2")
        val link = CallLink(null, null, null, ImsVoice.LTE, outgoing = true)
        val talking = quiet.copy(speech = codecs, callLink = link)
        val last = LastFigures()
        assertEquals(talking, last.fill(lteSim(talking), 10_000L).sim.diag)
        // A screen or a reading without the call's rows; handed over to NR, the access is the cell's.
        assertEquals(talking, last.fill(lteSim(quiet), 11_000L).sim.diag)
        assertEquals(talking, last.fill(lteSim(null), 12_000L).sim.diag)
        assertEquals(quiet.copy(speech = codecs, callLink = link.copy(access = null)), last.fill(lteSim(quiet, rat = Rat.NR), 13_000L).sim.diag)
        assertEquals(quiet, last.fill(lteSim(quiet), 14_000L).sim.diag)
        // Not the other SIM's, not on 2G, not beside a modem that counts.
        last.fill(lteSim(talking), 20_000L)
        assertEquals(quiet, last.fill(lteSim(quiet, slot = 1), 21_000L).sim.diag)
        assertEquals(quiet, last.fill(lteSim(quiet, rat = Rat.GSM), 21_000L).sim.diag)
        assertNull(last.fill(lteSim(quiet.copy(ratesMeasured = true)), 21_000L).sim.diag?.speech)
    }

    private fun lteSim(diag: DiagStats?, slot: Int = 0, rat: Rat = Rat.LTE): ResolvedSim {
        val cell = RadioCell(rat, CellRole.PRIMARY, pci = 174, arfcn = 1_300)
        return ResolvedSim(SimRadio(slot + 1, slot, "Test", NetworkMode.LTE, listOf(cell), diag), null, ResolvedCell(cell, null, null), emptyList(), emptyList())
    }

    @Test
    fun storedAndReadBack() {
        val mine = lte.reversed()
        val orders = PageOrders.NONE.with(PageSet.LTE, mine, lte)
        val text = orders.encode()
        assertEquals(orders, PageOrders.parse(text))
        assertEquals(mine, PageOrders.parse(text).of(PageSet.LTE))
        assertNull(PageOrders.parse(text).of(PageSet.NSA))
    }

    @Test
    fun theDefaultOrderIsForgotten() {
        val orders = PageOrders.NONE.with(PageSet.LTE, lte.reversed(), lte).with(PageSet.LTE, lte, lte)
        assertEquals("", orders.encode())
        assertNull(PageOrders.NONE.with(PageSet.LTE, lte.reversed(), lte).with(PageSet.LTE, null, lte).of(PageSet.LTE))
    }

    @Test
    fun junkIsIgnored() {
        assertEquals(PageOrders.NONE, PageOrders.parse(""))
        assertEquals(listOf(ModemPage.EVENTS, ModemPage.GRAPH), PageOrders.parse("lte=events,nope,graph,events;moon=graph;nr-sa=").of(PageSet.LTE))
        assertNull(PageOrders.parse("nr-sa=").of(PageSet.SA))
    }

    @Test
    fun withoutRootOneSetForEveryMode() {
        assertEquals(
            listOf(ModemPage.SESSIONS, ModemPage.GRAPH, ModemPage.CELLS, ModemPage.CONFIG, ModemPage.DATA, ModemPage.EVENTS),
            defaultPages(SourceKind.SHIZUKU, PageSet.PLAIN),
        )
        assertEquals(defaultPages(SourceKind.SHIZUKU, PageSet.PLAIN), defaultPages(SourceKind.ANDROID, PageSet.PLAIN))
    }

    @Test
    fun cdmaAndEvdoPillsOnlyOnceMet() {
        fun pills(onScreen: PageSet, picked: PageSet? = null, orders: PageOrders = PageOrders.NONE) =
            PageSet.MODES.filter { pillShown(it, onScreen, picked, orders) }
        assertEquals(listOf(PageSet.NSA, PageSet.SA, PageSet.LTE, PageSet.UMTS, PageSet.GSM), pills(PageSet.LTE))
        assertEquals(listOf(PageSet.NSA, PageSet.SA, PageSet.LTE, PageSet.UMTS, PageSet.CDMA, PageSet.GSM), pills(PageSet.CDMA))
        assertEquals(listOf(PageSet.NSA, PageSet.SA, PageSet.LTE, PageSet.UMTS, PageSet.EVDO, PageSet.GSM), pills(PageSet.LTE, picked = PageSet.EVDO))
        // Reordered while on 1xEV: kept on offer.
        val saved = PageOrders.parse("evdo=graph,data")
        assertEquals(listOf(PageSet.NSA, PageSet.SA, PageSet.LTE, PageSet.UMTS, PageSet.EVDO, PageSet.GSM), pills(PageSet.LTE, orders = saved))
        // An order of the removed TD-SCDMA set is dropped.
        assertEquals(PageOrders.NONE, PageOrders.parse("tdscdma=graph,data"))
    }

    @Test
    fun cdmaAndEvdoTitlesAreTheirNames() {
        val qc = SourceKind.QUALCOMM
        assertEquals("CDMA", PageSet.CDMA.label)
        assertEquals("1xEV", PageSet.EVDO.label)
        assertEquals("1xRTT Data", pageTitle(ModemPage.DATA, PageSet.CDMA, qc))
        assertEquals("1xEV Data", pageTitle(ModemPage.DATA, PageSet.EVDO, qc))
        assertEquals("CDMA Dedicated Mode", pageTitle(ModemPage.DEDICATED, PageSet.CDMA, qc))
        assertEquals("1xEV Dedicated Mode", pageTitle(ModemPage.DEDICATED, PageSet.EVDO, qc))
        assertEquals("1xEV Cell Graphing", pageTitle(ModemPage.GRAPH, PageSet.EVDO, qc))
        assertEquals("CDMA Cell Configurations", pageTitle(ModemPage.CONFIG, PageSet.CDMA, qc))
        assertEquals("CDMA", com.efira.app.modem.Rat.CDMA.label)
        assertEquals("1xEV", com.efira.app.modem.Rat.EVDO.label)
    }
}
