package com.efira.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import com.efira.app.R
import com.efira.app.modem.Rat
import com.efira.app.ui.modem.Level

/** Serving cell widget, mirroring the modem page and showing more as it grows; levels use the modem legends. */
class CellWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = ModemWidgets.refresh(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = ModemWidgets.refresh(context)

    internal companion object {
        private val SMALL = SizeF(40f, 40f)
        private val WIDE = SizeF(200f, 40f)
        /** Adds the title and the panel's first line. */
        private val MEDIUM = SizeF(200f, 130f)
        /** Adds the panel's second line and the site. */
        private val LARGE = SizeF(200f, 185f)
        /** As [LARGE] plus the carriers: two, then six. */
        private val TALL = SizeF(200f, 250f)
        private val TALLER = SizeF(200f, 330f)

        private val SIZES = listOf(SMALL, WIDE, MEDIUM, LARGE, TALL, TALLER)

        fun push(context: Context, view: ServingView?, live: Boolean) {
            if (WidgetKit.ids(context, CellWidget::class.java).isEmpty()) return
            WidgetKit.push(context, CellWidget::class.java, SIZES) { size -> draw(context, size, view, live) }
        }

        /** The widget's views at [width] × [height] dp, for debug snapshots (WidgetSnapshots). */
        internal fun views(context: Context, width: Float, height: Float): RemoteViews =
            draw(context, SIZES.lastOrNull { it.width <= width && it.height <= height } ?: SMALL, ModemWidgets.cellNow(context), ModemWidgets.live)

        private fun draw(context: Context, size: SizeF, view: ServingView?, live: Boolean): RemoteViews {
            val layout = when (size) {
                SMALL -> R.layout.widget_cell_small
                WIDE -> R.layout.widget_cell_wide
                else -> R.layout.widget_cell_large
            }
            val views = RemoteViews(context.packageName, layout)
            WidgetKit.taps(context, views, live)
            // When not live, show only a reading with a cell (the last one there was).
            val shown = view?.takeIf { live || it.none == null }
            val status = when {
                shown == null -> context.getString(if (live) R.string.widget_reading else R.string.widget_not_reading)
                shown.none != null -> context.getString(shown.none.text)
                else -> null
            }
            WidgetKit.status(views, status)
            if (shown == null || status != null) return views

            val old = !live
            val rat = shown.rat ?: Rat.LTE
            val legends = WidgetKit.legends(context, shown.slot)
            val level = WidgetKit.levelOf(rat)
            views.setTextViewText(R.id.cell_band, shown.band ?: rat.label)
            views.setTextViewText(R.id.cell_level_label, WidgetKit.levelName(rat))
            WidgetKit.level(views, R.id.cell_level_bar, R.id.cell_level, legends, level, rat, shown.level, old)
            if (size == SMALL || size == WIDE) views.setTextViewText(R.id.cell_mode, shown.mode ?: rat.label)
            if (size == SMALL) return views

            WidgetKit.level(views, R.id.cell_sinr_bar, R.id.cell_sinr, legends, Level.SINR, rat, shown.sinr, old)
            views.setTextViewText(R.id.cell_pci_label, WidgetKit.codeName(rat))
            views.setTextViewText(R.id.cell_pci, id(shown.pci) ?: WidgetKit.DASH)
            views.setTextViewText(R.id.cell_arfcn_label, WidgetKit.channelName(rat))
            views.setTextViewText(R.id.cell_arfcn, shown.arfcn?.toString() ?: WidgetKit.DASH)
            if (size == WIDE) return views

            views.setTextViewText(R.id.cell_title, shown.mode ?: rat.label)
            views.setTextViewText(R.id.cell_ca, shown.aggregation.orEmpty())
            val sim = if (shown.sims > 1 && shown.slot >= 0) context.getString(R.string.widget_sim, shown.slot + 1) else null
            views.setTextViewText(R.id.cell_network, listOfNotNull(shown.network, sim).joinToString(" · "))
            views.setViewVisibility(R.id.cell_time, if (old) View.VISIBLE else View.GONE)
            if (old) views.setTextViewText(R.id.cell_time, WidgetKit.time(context, shown.at))
            val site = shown.site?.let { name -> listOfNotNull(name, shown.siteM?.let { WidgetKit.distance(it, shown.siteAbout) }).joinToString(" · ") }
            views.setViewVisibility(R.id.cell_site, if (site != null && size != MEDIUM) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.cell_row2, if (size == MEDIUM) View.GONE else View.VISIBLE)
            views.setTextViewText(R.id.cell_site, site.orEmpty())
            views.setTextViewText(R.id.cell_tac_label, WidgetKit.areaName(rat))
            views.setTextViewText(R.id.cell_tac, id(shown.tac) ?: WidgetKit.DASH)
            views.setTextViewText(R.id.cell_identity_label, if (rat == Rat.LTE) "eNB / Cell" else WidgetKit.identityName(rat))
            views.setTextViewText(R.id.cell_identity, id(shown.identity) ?: WidgetKit.DASH)
            views.setTextViewText(R.id.cell_rsrq, WidgetKit.number(shown.rsrq) ?: WidgetKit.DASH)

            views.removeAllViews(R.id.cell_carriers)
            val room = when (size) {
                TALLER -> 6
                TALL -> 2
                else -> 0
            }
            views.setViewVisibility(R.id.cell_carriers_head, if (shown.carriers.isEmpty() || room == 0) View.GONE else View.VISIBLE)
            val carriers = shown.carriers
            // If they don't fit, the last line shows how many more instead of a carrier.
            val listed = if (carriers.size > room) carriers.take((room - 1).coerceAtLeast(0)) else carriers
            for ((index, carrier) in listed.withIndex()) {
                val row = RemoteViews(context.packageName, R.layout.widget_cell_carrier)
                row.setTextViewText(R.id.carrier_role, "S${index + 1}")
                row.setTextViewText(R.id.carrier_band, carrier.band ?: carrier.rat.label)
                row.setTextViewText(R.id.carrier_mhz, carrier.mhz?.toString() ?: WidgetKit.DASH)
                row.setTextViewText(R.id.carrier_pci, id(carrier.pci) ?: WidgetKit.DASH)
                WidgetKit.level(row, R.id.carrier_level_bar, R.id.carrier_level, legends, WidgetKit.levelOf(carrier.rat), carrier.rat, carrier.level, old)
                views.addView(R.id.cell_carriers, row)
            }
            if (room > 0 && listed.size < carriers.size) {
                val row = RemoteViews(context.packageName, R.layout.widget_cell_carrier)
                row.setTextViewText(R.id.carrier_band, context.getString(R.string.widget_more, carriers.size - listed.size))
                row.setViewVisibility(R.id.carrier_level_box, View.INVISIBLE)
                views.addView(R.id.cell_carriers, row)
            }
            return views
        }

        /** An identity, hidden while identities are hidden, as on the modem page. */
        private fun id(value: Any?): String? = value?.toString()?.let { if (com.efira.app.ui.settings.HiddenIds.on) WidgetKit.DASH else it }
    }
}
