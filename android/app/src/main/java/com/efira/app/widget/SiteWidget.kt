package com.efira.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import com.efira.app.R
import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemState
import com.efira.app.modem.Rat
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Widget for the serving cell's site from the loaded cell files: bearing (a north-up compass, since the widget doesn't
 * know the phone's heading), distance, the cell's sector and the phone's angle off its axis. A cell missing from the
 * files is identified instead.
 */
class SiteWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = ModemWidgets.refresh(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = ModemWidgets.refresh(context)

    /**
     * Site widget data: the file's site and cell ([exact]: matched by cell identity, else by channel and code),
     * distance and [bearing] from the phone (degrees from north), the sector [azimuth] and the phone's angle off its
     * axis ([off]), and whether the site's place is approximate ([about]); otherwise the cell itself ([band], [pci], [identity]) or why there is none.
     */
    internal class SiteView(
        val at: Long,
        val none: NoCell?,
        val hasFiles: Boolean,
        val site: String?,
        val cell: String?,
        val exact: Boolean,
        val distanceM: Double?,
        val bearing: Int?,
        val azimuth: Int?,
        val off: Int?,
        val rat: Rat?,
        val band: String?,
        val pci: Int?,
        val identity: String?,
        val about: Boolean = false,
    ) {
        /** What a redraw would show (distance rounded to 10 m, angles to 5°); an equal value needs no redraw. */
        fun drawn(): String = listOf(
            none, hasFiles, site, cell, exact, distanceM?.let { (it / 10).roundToInt() }, about, bearing?.let { it / 5 }, azimuth, off?.let { it / 5 }, rat, band, pci, identity,
        ).joinToString("|")

        fun toJson(): JSONObject = JSONObject().apply {
            put("at", at)
            putOpt("none", none?.name)
            put("hasFiles", hasFiles)
            putOpt("site", site)
            putOpt("cell", cell)
            put("exact", exact)
            putOpt("distanceM", distanceM?.takeIf { it.isFinite() })
            if (about) put("about", true)
            putOpt("bearing", bearing)
            putOpt("azimuth", azimuth)
            putOpt("off", off)
            putOpt("rat", rat?.name)
            putOpt("band", band)
            putOpt("pci", pci)
            putOpt("identity", identity)
        }

        companion object {
            fun of(state: ModemState, serving: ServingView, hasFiles: Boolean): SiteView {
                // The SIM the serving-cell widget shows.
                val sim = state.sims.firstOrNull { it.sim.slot == serving.slot } ?: state.sims.firstOrNull { it.primary != null }
                val match = sim?.primary?.file
                val phone = state.location
                val site = match?.site
                val bearing = if (phone != null && site != null) bearing(phone, LatLon(site.lat, site.lon)) else null
                val azimuth = match?.cell?.azimuth?.takeIf { it >= 0 }
                // The phone as seen from the site: the reverse bearing, against the sector axis.
                val off = if (azimuth != null && bearing != null) angle(azimuth, (bearing + 180) % 360) else null
                val distance = match?.distanceM ?: if (phone != null && site != null) Geo.distance(phone.lat, phone.lon, site.lat, site.lon) else null
                return SiteView(
                    at = serving.at, none = serving.none, hasFiles = hasFiles,
                    site = site?.name?.ifBlank { null }, cell = match?.cell?.name?.ifBlank { null }, exact = match?.exact ?: false,
                    distanceM = distance, about = site?.approximate == true, bearing = bearing, azimuth = azimuth, off = off,
                    rat = serving.rat, band = serving.band, pci = serving.pci, identity = serving.identity,
                )
            }

            fun fromJson(json: JSONObject): SiteView {
                fun text(key: String) = if (json.has(key)) json.optString(key).ifEmpty { null } else null
                fun int(key: String) = if (json.has(key)) json.optInt(key) else null
                return SiteView(
                    at = json.optLong("at"),
                    none = text("none")?.let { runCatching { NoCell.valueOf(it) }.getOrNull() },
                    hasFiles = json.optBoolean("hasFiles"),
                    site = text("site"), cell = text("cell"), exact = json.optBoolean("exact"),
                    distanceM = if (json.has("distanceM")) json.optDouble("distanceM").takeIf { it.isFinite() } else null,
                    about = json.optBoolean("about"),
                    bearing = int("bearing"), azimuth = int("azimuth"), off = int("off"),
                    rat = text("rat")?.let { runCatching { Rat.valueOf(it) }.getOrNull() },
                    band = text("band"), pci = int("pci"), identity = text("identity"),
                )
            }

            /** Bearing from [from] to [to], degrees from north (0…359). */
            fun bearing(from: LatLon, to: LatLon): Int {
                val lat1 = Math.toRadians(from.lat)
                val lat2 = Math.toRadians(to.lat)
                val dLon = Math.toRadians(to.lon - from.lon)
                val y = sin(dLon) * cos(lat2)
                val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
                return ((Math.toDegrees(atan2(y, x)) + 360).roundToInt()) % 360
            }

            /** Angle between two bearings, 0…180. */
            fun angle(a: Int, b: Int): Int = abs(((a - b) % 360 + 540) % 360 - 180)
        }
    }

    internal companion object {
        private val SIZES = listOf(SizeF(40f, 40f))
        private const val RING = 0xFF8A949A.toInt()
        private const val ARROW = 0xFF2F86B0.toInt()
        private val POINTS = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

        fun push(context: Context, view: SiteView?, live: Boolean) {
            if (WidgetKit.ids(context, SiteWidget::class.java).isEmpty()) return
            WidgetKit.push(context, SiteWidget::class.java, SIZES) { draw(context, view, live) }
        }

        /** The widget's views now, or for [view] (debug snapshots, WidgetSnapshots). */
        internal fun views(context: Context, view: SiteView? = null): RemoteViews =
            draw(context, view ?: ModemWidgets.siteNow(context), if (view != null) true else ModemWidgets.live)

        private fun draw(context: Context, view: SiteView?, live: Boolean): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_site)
            WidgetKit.taps(context, views, live)
            val shown = view?.takeIf { live || it.none == null }
            val status = when {
                shown == null -> context.getString(if (live) R.string.widget_reading else R.string.widget_not_reading)
                shown.none != null -> context.getString(shown.none.text)
                !shown.hasFiles -> context.getString(R.string.widget_site_no_files)
                else -> null
            }
            WidgetKit.status(views, status)
            if (shown == null || status != null) return views

            if (shown.site == null) {
                // The files lack this cell: identify it instead.
                views.setViewVisibility(R.id.site_compass, View.GONE)
                views.setTextViewText(R.id.site_name, context.getString(R.string.widget_site_unknown))
                val rat = shown.rat ?: Rat.LTE
                views.setTextViewText(R.id.site_where, listOfNotNull(shown.band, shown.pci?.let { "${WidgetKit.codeName(rat)} ${id(it)}" }).joinToString(" · "))
                views.setTextViewText(R.id.site_cell, shown.identity?.let { "${WidgetKit.identityName(rat)} ${id(it)}" }.orEmpty())
                return views
            }
            views.setViewVisibility(R.id.site_compass, View.VISIBLE)
            val density = context.resources.displayMetrics.density
            views.setImageViewBitmap(R.id.site_compass, compass((52 * density).roundToInt(), shown.bearing, !live))
            views.setTextViewText(R.id.site_name, shown.site)
            views.setTextViewText(R.id.site_where, when {
                shown.bearing != null && shown.distanceM != null -> "${WidgetKit.distance(shown.distanceM, shown.about)} · ${POINTS[((shown.bearing + 22) % 360) / 45]}"
                shown.distanceM != null -> WidgetKit.distance(shown.distanceM, shown.about)
                else -> context.getString(R.string.widget_site_no_place)
            })
            views.setTextViewText(R.id.site_cell, listOfNotNull(
                shown.azimuth?.let { context.getString(R.string.widget_site_sector, it) },
                shown.off?.let { context.getString(R.string.widget_site_off, it) },
                context.getString(R.string.widget_site_guess).takeIf { !shown.exact },
                if (live) null else WidgetKit.time(context, shown.at),
            ).joinToString(" · ").ifEmpty { shown.cell.orEmpty() })
            return views
        }

        /** North-up compass bitmap with an arrow towards the site (none while the bearing is unknown). */
        private fun compass(size: Int, bearing: Int?, old: Boolean): Bitmap {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val unit = size / 52f
            val middle = size / 2f
            val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RING; style = Paint.Style.STROKE; strokeWidth = 1.5f * unit }
            canvas.drawCircle(middle, middle, 22 * unit, ring)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RING }
            canvas.drawPath(Path().apply { moveTo(middle, 1 * unit); lineTo(middle - 2.5f * unit, 6 * unit); lineTo(middle + 2.5f * unit, 6 * unit); close() }, fill)
            if (bearing != null) {
                fill.color = if (old) RING else ARROW
                canvas.save()
                canvas.rotate(bearing.toFloat(), middle, middle)
                canvas.drawPath(Path().apply {
                    moveTo(middle, middle - 18 * unit)
                    lineTo(middle - 7 * unit, middle + 6 * unit)
                    lineTo(middle, middle + 2 * unit)
                    lineTo(middle + 7 * unit, middle + 6 * unit)
                    close()
                }, fill)
                canvas.restore()
            }
            return bitmap
        }

        /** An identity, hidden while identities are hidden, as on the modem page. */
        private fun id(value: Any): String = value.toString().let { if (com.efira.app.ui.settings.HiddenIds.on) WidgetKit.DASH else it }
    }
}
