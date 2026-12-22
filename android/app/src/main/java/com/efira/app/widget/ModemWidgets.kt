package com.efira.app.widget

import android.content.Context
import com.efira.app.EfiraApp
import com.efira.app.modem.ForcingPresets
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Feeds the modem widgets. While the modem service reads ([follow]) and the screen is on, the serving cell is pushed at
 * most every [PUSH_MS] and only on change, the level chart every [CHART_MS] and at once on a cell change. The last
 * reading with a cell and the chart are stored, so a widget drawn while nothing reads ([refresh]) gets them, marked
 * as not live, with a start action.
 */
internal object ModemWidgets {
    /** Minimum interval between serving-cell redraws while the modem is read. */
    private const val PUSH_MS = 2_000L

    /** Level chart redraw interval while the modem is read (it is a bitmap, so not on every reading). */
    private const val CHART_MS = 10_000L

    /** Minimum interval between speed test widget redraws during a test. */
    private const val SPEED_MS = 1_000L

    /** How often the last reading and the chart's half hour are stored while reading (and once at the end). */
    private const val KEEP_MS = 30_000L
    private const val KEEP_CHART_MS = 120_000L

    private const val PREFS = "widgets"
    private const val KEY_CELL = "cell"
    private const val KEY_SITE = "site"
    /** Chart points are stored separately: there are many, and they are written less often. */
    private const val PREFS_CHART = "widgets_chart"
    private const val KEY_CHART = "points"

    /** Serializes redraws; a redraw from a [follow] run that has ended is skipped ([run]). */
    private val lock = Any()
    private var run = 0

    /** True while the modem service reads, so the widgets are live. */
    @Volatile
    var live = false
        private set

    /** The newest reading, live or not. */
    @Volatile
    private var cell: ServingView? = null
    private var cellDrawn: String? = null
    private var cellDrawnAt = 0L

    /** The newest reading's site, for the site widget. */
    @Volatile
    private var site: SiteWidget.SiteView? = null
    private var siteDrawn: String? = null
    private var siteDrawnAt = 0L
    private var keptAt = 0L

    /** The level chart's half hour: loaded once, then extended with every reading. */
    @Volatile
    private var trace: SignalTrace? = null
    private var chartDrawnAt = 0L
    private var chartKeptAt = 0L
    private var logDrawn: String? = null
    private var speedDrawn: String? = null
    private var speedDrawnAt = 0L

    /** The SIM the forcing widget was drawn for; redrawn when the current SIM changes. */
    private var forcingSlot = -1

    /** Runs in the modem service's scope for as long as it does, passing every reading to the widgets. */
    suspend fun follow(context: Context, services: EfiraApp.Services) {
        val app = context.applicationContext
        val mine = synchronized(lock) {
            live = true
            cellDrawn = null
            siteDrawn = null
            chartDrawnAt = 0
            logDrawn = null
            forcingSlot = -1
            speedDrawn = null
            ++run
        }
        val chart = traceOf(app)
        coroutineScope {
            launch {
                services.modem.state.collect { state ->
                    val view = ServingView.of(state, dataSlot(app))
                    val hasFiles = services.cellFiles.index.value.isEmpty.not()
                    reading(app, view, SiteWidget.SiteView.of(state, view, hasFiles), chart, mine)
                }
            }
            // Forcing widget: redraw when templates or the modem's forcing change (also from inside the app), and read
            // the SIM's forcing once the modem is read.
            launch {
                combine(services.modem.forcing, ForcingPresets.of(app).all) { _, _ -> }.collect {
                    synchronized(lock) { if (mine == run) ForcingWidget.push(app) }
                }
            }
            launch {
                services.modem.state.first { it.source != null }
                ForcingWidget.readOnce(app)
            }
            // Speed test widget: during a test (speed so far, at most every second) and at its end.
            launch {
                // Without the widget the history may wait; one placed later is drawn by [refresh].
                if (WidgetKit.ids(app, SpeedWidget::class.java).isNotEmpty()) services.speedTests.historyReady()
                combine(services.speedTests.state, services.speedTests.history) { _, _ -> }.collect {
                    val view = SpeedWidget.now(app)
                    val now = System.currentTimeMillis()
                    synchronized(lock) {
                        if (mine != run || !WidgetKit.screenOn(app)) return@collect
                        if (view.drawn == speedDrawn && (!view.running || now - speedDrawnAt < SPEED_MS)) return@collect
                        speedDrawn = view.drawn
                        speedDrawnAt = now
                        SpeedWidget.push(app, view)
                    }
                }
            }
        }
    }

    private fun reading(context: Context, view: ServingView, place: SiteWidget.SiteView, chart: SignalTrace, mine: Int) {
        cell = view
        site = place
        val moved = chart.add(view)
        val now = System.currentTimeMillis()
        if (view.none == null && now - keptAt > KEEP_MS) {
            keptAt = now
            keep(context, view, place)
        }
        if (now - chartKeptAt > KEEP_CHART_MS) {
            chartKeptAt = now
            // A hundred kilobytes each time: only for a widget to draw after a restart.
            if (WidgetKit.ids(context, SignalWidget::class.java).isNotEmpty()) keepChart(context, chart)
        }
        if (!WidgetKit.screenOn(context) || com.efira.app.modem.AppFront.focused) return
        val drawn = view.drawn() + "|" + com.efira.app.ui.settings.HiddenIds.on
        synchronized(lock) {
            if (mine != run || !live) return
            if (drawn != cellDrawn && now - cellDrawnAt >= PUSH_MS) {
                cellDrawn = drawn
                cellDrawnAt = now
                CellWidget.push(context, view, live = true)
            }
            val siteKey = place.drawn() + "|" + com.efira.app.ui.settings.HiddenIds.on
            if (siteKey != siteDrawn && now - siteDrawnAt >= PUSH_MS) {
                siteDrawn = siteKey
                siteDrawnAt = now
                SiteWidget.push(context, place, live = true)
            }
            if (moved || now - chartDrawnAt >= CHART_MS) {
                chartDrawnAt = now
                SignalWidget.push(context, view, chart.points(), live = true)
            }
            if (view.slot != forcingSlot && view.none == null) {
                forcingSlot = view.slot
                ForcingWidget.push(context)
            }
            val log = LogWidget.now(context)
            if (log.drawn != logDrawn) {
                logDrawn = log.drawn
                LogWidget.push(context, log)
            }
        }
    }

    /** The mobile data SIM, queried from Android at most every [DATA_SLOT_MS] (readings come twice a second). */
    private fun dataSlot(context: Context): Int? {
        val now = System.currentTimeMillis()
        if (now - dataSlotAt > DATA_SLOT_MS) {
            dataSlotAt = now
            dataSlotNow = runCatching { com.efira.app.modem.SimControl.dataSlot(context) }.getOrNull()
        }
        return dataSlotNow
    }
    private var dataSlotNow: Int? = null
    private var dataSlotAt = 0L
    private const val DATA_SLOT_MS = 15_000L

    /** Called when the modem service ends: widgets show the last reading with a cell as not live. */
    fun stopped(context: Context) {
        synchronized(lock) {
            run++
            live = false
            cell?.takeIf { it.none == null }?.let { keep(context, it, site) }
            trace?.let { keepChart(context, it) }
            draw(context)
        }
    }

    /** Redraws every widget from the current state: after a widget is placed or resized, a reboot, an app update. */
    fun refresh(context: Context) {
        synchronized(lock) {
            cellDrawn = null
            siteDrawn = null
            logDrawn = null
            draw(context)
        }
    }

    private fun draw(context: Context) {
        val view = cellNow(context)
        CellWidget.push(context, view, live)
        SignalWidget.push(context, view, signalNow(context), live)
        LogWidget.push(context, LogWidget.now(context))
        ForcingWidget.push(context)
        // In a process started for the widgets the history is still being read.
        val app = context.applicationContext as EfiraApp
        app.scope.launch {
            app.services.speedTests.historyReady()
            synchronized(lock) { SpeedWidget.push(app, SpeedWidget.now(app)) }
        }
        SiteWidget.push(context, siteNow(context), live)
    }

    /** The reading the serving-cell widget shows: the newest while live, else the last stored one. */
    fun cellNow(context: Context): ServingView? = if (live) cell else kept(context)

    /** The site the site widget shows: the newest reading's while live, else the last stored one's. */
    fun siteNow(context: Context): SiteWidget.SiteView? = if (live) site else
        prefs(context).getString(KEY_SITE, null)?.let { runCatching { SiteWidget.SiteView.fromJson(JSONObject(it)) }.getOrNull() }

    /** The level chart's points now. */
    fun signalNow(context: Context): List<SignalPoint> = traceOf(context).points()

    private fun traceOf(context: Context): SignalTrace = trace ?: synchronized(this) {
        trace ?: (context.getSharedPreferences(PREFS_CHART, Context.MODE_PRIVATE).getString(KEY_CHART, null)
            ?.let(SignalTrace::fromJson) ?: SignalTrace()).also { trace = it }
    }

    private fun keep(context: Context, view: ServingView, place: SiteWidget.SiteView?) {
        runCatching {
            prefs(context).edit().putString(KEY_CELL, view.toJson().toString())
                .apply { if (place != null) putString(KEY_SITE, place.toJson().toString()) }.apply()
        }
    }

    private fun keepChart(context: Context, chart: SignalTrace) {
        runCatching { context.getSharedPreferences(PREFS_CHART, Context.MODE_PRIVATE).edit().putString(KEY_CHART, chart.toJson()).apply() }
    }

    private fun kept(context: Context): ServingView? =
        prefs(context).getString(KEY_CELL, null)?.let { runCatching { ServingView.fromJson(JSONObject(it)) }.getOrNull() }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
