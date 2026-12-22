package com.efira.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import com.efira.app.R
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.ForcingPreset
import com.efira.app.modem.ForcingPresets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Widget with the stored forcing templates, Auto (clear all) first. A click applies a template to the current SIM
 * through ForcingPreset.applyFrom (one change at a time, rolled back if one fails). Needs root or Shizuku; the work
 * runs in WidgetActions.
 */
class ForcingWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = ModemWidgets.refresh(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = ModemWidgets.refresh(context)

    internal companion object {
        /** Auto's id; no template uses it (theirs are UUIDs or "starter-…"). */
        const val AUTO = "auto"

        /** Size per number of button rows: title and status line, then 40 dp per row. */
        private val SIZES = (1..6).map { rows -> SizeF(150f, 60f + rows * 40f) }

        /** How long the last click's result message is kept before the current forcing is drawn again. */
        private const val SAID_MS = 120_000L

        /** Title of the template being applied, and the change in progress. */
        @Volatile
        private var busy: String? = null
        @Volatile
        private var step: String? = null

        /** The last error, or the modem channel's message about it, and when. */
        @Volatile
        private var said: String? = null
        @Volatile
        private var saidAt = 0L

        /** The SIM the widget controls: the current one (as in the serving-cell widget), else the first. */
        fun slot(context: Context): Int = ModemWidgets.cellNow(context)?.slot?.takeIf { it >= 0 } ?: 0

        fun push(context: Context) {
            if (WidgetKit.ids(context, ForcingWidget::class.java).isEmpty()) return
            WidgetKit.push(context, ForcingWidget::class.java, SIZES) { size -> draw(context, SIZES.indexOf(size) + 1) }
        }

        /** The widget's views at [height] dp, for debug snapshots (WidgetSnapshots). */
        internal fun views(context: Context, height: Float): RemoteViews = draw(context, (SIZES.lastOrNull { it.height <= height } ?: SIZES.first()).let { SIZES.indexOf(it) + 1 })

        private fun draw(context: Context, rows: Int): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_forcing)
            views.setOnClickPendingIntent(android.R.id.background, WidgetKit.openApp(context))
            val slot = slot(context)
            val sims = ModemWidgets.cellNow(context)?.sims ?: 1
            val title = context.getString(R.string.widget_forcing_title)
            views.setTextViewText(R.id.forcing_title, if (sims > 1) "$title · ${context.getString(R.string.widget_sim, slot + 1)}" else title)
            val state = WidgetKit.services(context).modem.forcing.value[slot]
            views.setTextViewText(R.id.forcing_state, line(context, state))

            val presets = ForcingPresets.of(context).all.value
            val buttons = listOf(AUTO to context.getString(R.string.widget_forcing_auto)) + presets.map { it.id to it.title }
            views.removeAllViews(R.id.forcing_rows)
            for (pair in buttons.take(rows * 2).chunked(2)) {
                val row = RemoteViews(context.packageName, R.layout.widget_forcing_row)
                for ((id, name) in pair) {
                    val on = state != null && busy == null && (if (id == AUTO) !state.any else presets.first { it.id == id }.heldBy(state))
                    val pill = RemoteViews(context.packageName, if (on) R.layout.widget_forcing_pill_on else R.layout.widget_forcing_pill)
                    pill.setTextViewText(R.id.forcing_pill, name)
                    pill.setOnClickPendingIntent(R.id.forcing_pill, WidgetActions.applyPreset(context, id, slot))
                    row.addView(R.id.forcing_row, pill)
                }
                // An odd last button takes half the row like the others.
                if (pair.size == 1) row.addView(R.id.forcing_row, RemoteViews(context.packageName, R.layout.widget_forcing_pill).apply { setViewVisibility(R.id.forcing_pill, View.INVISIBLE) })
                views.addView(R.id.forcing_rows, row)
            }
            return views
        }

        private fun line(context: Context, state: Forcing?): String {
            busy?.let { name ->
                val doing = if (name == AUTO) context.getString(R.string.widget_forcing_clearing) else context.getString(R.string.widget_forcing_applying, name)
                return listOfNotNull(doing, step).joinToString(" ")
            }
            said?.takeIf { System.currentTimeMillis() - saidAt < SAID_MS }?.let { return it }
            return when {
                state == null -> context.getString(R.string.widget_forcing_unknown)
                !state.any -> context.getString(R.string.widget_forcing_free)
                else -> context.getString(R.string.widget_forcing_held, ForcingPreset.of(state).summary().ifEmpty { "…" })
            }
        }

        /**
         * Applies template [id] (Auto clears all) to the SIM in [slot], one at a time. Reads the current forcing first,
         * requesting root as app start does, since a click may come before that.
         */
        suspend fun apply(context: Context, id: String, slot: Int) {
            if (busy != null) return
            val modem = WidgetKit.services(context).modem
            val preset = ForcingPresets.of(context).all.value.firstOrNull { it.id == id }
            if (id != AUTO && preset == null) return
            busy = if (id == AUTO) AUTO else preset!!.title
            step = null
            said = null
            push(context)
            try {
                if (modem.state.value.source == null) withContext(Dispatchers.IO) { com.efira.app.modem.qc.RootShell.ask() }
                val read = modem.force(slot)
                val start = read.state ?: return tell(read.error ?: read.note)
                if (preset == null) {
                    if (start.any) modem.force(slot, ForcingCommand.ClearAll(start)).let { tell(it.error ?: it.note) }
                } else {
                    val result = preset.after(ForcingPresets.of(context).all.value, start).applyFrom(start, { modem.force(slot, it, hold = true) }, { modem.settleForcing(slot) }) { command ->
                        step = command.describe()
                        push(context)
                    }
                    tell(result.error?.let { if (result.undone) it + "\n" + context.getString(R.string.modem_preset_undone) else it } ?: result.note)
                }
            } finally {
                busy = null
                step = null
                push(context)
            }
        }

        private fun tell(text: String?) {
            said = text
            saidAt = System.currentTimeMillis()
        }

        /**
         * Reads the SIM's current forcing once the modem is read, for the template buttons. Only
         * with a forcing widget placed, root or Shizuku ready, and the state not known yet.
         */
        suspend fun readOnce(context: Context) {
            if (WidgetKit.ids(context, ForcingWidget::class.java).isEmpty()) return
            val modem = WidgetKit.services(context).modem
            val slot = slot(context)
            if (slot in modem.forcing.value) return
            val ready = modem.forcibleWithRoot(modem.state.value.source) ||
                modem.shizuku.status.value.phase == com.efira.app.modem.shizuku.ShizukuForcing.Phase.READY
            if (ready) modem.force(slot)
        }
    }
}
