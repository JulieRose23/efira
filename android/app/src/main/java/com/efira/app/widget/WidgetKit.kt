package com.efira.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import com.efira.app.EfiraApp
import com.efira.app.MainActivity
import com.efira.app.R
import com.efira.app.modem.ModemService
import com.efira.app.modem.Rat
import com.efira.app.ui.modem.LegendKey
import com.efira.app.ui.modem.Legends
import com.efira.app.ui.modem.Level
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Shared widget helpers: pushing to the launcher, click intents, bars and number formats. */
internal object WidgetKit {
    /** Placeholder for a missing value, as on the modem pages. */
    const val DASH = "–"

    /** Bar fill opacity as on the modem pages: [FILL_FROM] at the start, [FILL_TO] where the level ends. */
    private const val FILL_FROM = 0.78f
    private const val FILL_TO = 0.5f

    /** Fill factor for a reading that is no longer live. */
    private const val OLD_FILL = 0.45f

    /** A bar's fill is drawn this many pixels wide and one high; the launcher stretches it to the bar. */
    private const val FILL_STEPS = 96

    private const val REQUEST_OPEN = 1
    private const val REQUEST_START = 2

    fun services(context: Context): EfiraApp.Services = (context.applicationContext as EfiraApp).services

    /** Widget ids of [provider]; empty if none are placed. */
    fun ids(context: Context, provider: Class<out AppWidgetProvider>): IntArray =
        runCatching { AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, provider)) }.getOrNull() ?: IntArray(0)

    /**
     * Draws every widget of [provider]. [sizes]: the minimum size (dp) of each layout, smallest first. Android 12+ gets
     * all of them and picks the largest that fits, also during a resize; older versions get the one for each
     * widget's current size (redrawn on change, onAppWidgetOptionsChanged).
     */
    fun push(context: Context, provider: Class<out AppWidgetProvider>, sizes: List<SizeF>, build: (SizeF) -> RemoteViews) {
        val ids = ids(context, provider).takeIf { it.isNotEmpty() } ?: return
        val manager = AppWidgetManager.getInstance(context)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.updateAppWidget(ids, RemoteViews(sizes.associateWith(build)))
            } else {
                for (id in ids) manager.updateAppWidget(id, build(fitting(manager.getAppWidgetOptions(id), sizes)))
            }
        }
    }

    /** The largest of [sizes] that fits the widget in portrait (its narrowest width, its tallest height). */
    private fun fitting(options: Bundle, sizes: List<SizeF>): SizeF {
        val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
        val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        return sizes.lastOrNull { it.width <= width && it.height <= height } ?: sizes.first()
    }

    /** Opens the app as the launcher icon does. */
    fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, REQUEST_OPEN,
        Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Starts reading the modem in the background (ModemService) without opening the app. */
    fun startReading(context: Context): PendingIntent = PendingIntent.getForegroundService(
        context, REQUEST_START, Intent(context, ModemService::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Sets the widget's click intent: open the app, or start reading while nothing reads. */
    fun taps(context: Context, views: RemoteViews, live: Boolean) {
        views.setOnClickPendingIntent(android.R.id.background, openApp(context))
        views.setViewVisibility(R.id.widget_start, if (live) View.GONE else View.VISIBLE)
        if (!live) views.setOnClickPendingIntent(R.id.widget_start, startReading(context))
    }

    /** Shows [text] instead of the widget's values, or the values if null. */
    fun status(views: RemoteViews, text: String?) {
        views.setViewVisibility(R.id.widget_data, if (text == null) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.widget_status, if (text == null) View.GONE else View.VISIBLE)
        views.setTextViewText(R.id.widget_status, text.orEmpty())
    }

    /**
     * A level on its bar, as the modem pages draw it ([com.efira.app.ui.modem.Bar]): [text] over a faint track
     * (widget_bar), the level's [color] over the [ratio] part, fading towards its end, translucent when [old].
     * Without a value: the track and a dash.
     */
    fun bar(views: RemoteViews, bar: Int, text: Int, value: String?, color: Int?, ratio: Float, old: Boolean) {
        views.setTextViewText(text, value ?: DASH)
        views.setImageViewBitmap(bar, fill(if (value == null) null else color, ratio, old))
    }

    private fun fill(color: Int?, ratio: Float, old: Boolean): Bitmap {
        val bitmap = Bitmap.createBitmap(FILL_STEPS, 1, Bitmap.Config.ARGB_8888)
        if (color == null || ratio <= 0f) return bitmap
        val end = (FILL_STEPS * ratio).roundToInt().coerceIn(1, FILL_STEPS)
        val rgb = color and 0x00FFFFFF
        for (x in 0 until end) {
            val share = if (end == 1) 0f else x / (end - 1f)
            val alpha = (FILL_FROM + (FILL_TO - FILL_FROM) * share) * (if (old) OLD_FILL else 1f)
            bitmap.setPixel(x, 0, ((alpha * 255).roundToInt() shl 24) or rgb)
        }
        return bitmap
    }

    /** The modem colour legends for the SIM in [slot], customised ones included, as the modem pages use them. */
    fun legends(context: Context, slot: Int): Legends {
        val stored = services(context).settings.modemLegends
        return Legends.parse(stored.all.value).under(stored.own(slot).value?.let(Legends::parse))
    }

    /** [value]'s colour by the legend of [level] on [rat]. */
    fun color(legends: Legends, level: Level, rat: Rat, value: Double?): Int? =
        value?.let { legends.of(LegendKey.of(level, rat)).color(it, level.betterUp).toArgb() }

    /** How much of a bar [value] fills by the legend of [level] on [rat], as on the modem's pages. */
    fun ratio(legends: Legends, level: Level, rat: Rat, value: Double?): Float =
        legends.of(LegendKey.of(level, rat)).ratio(value, rootShaped = level == Level.BLER)

    /** A level on its bar by the legend of [level] on [rat] ([bar]). */
    fun level(views: RemoteViews, bar: Int, text: Int, legends: Legends, level: Level, rat: Rat, value: Double?, old: Boolean) =
        bar(views, bar, text, number(value), color(legends, level, rat, value), ratio(legends, level, rat, value), old)

    /** The level metric of a technology: RSRP, RSCP, RSSI, RxLev. */
    fun levelOf(rat: Rat): Level = when (rat) {
        Rat.LTE, Rat.NR -> Level.RSRP
        Rat.WCDMA -> Level.RSCP
        Rat.CDMA, Rat.EVDO -> Level.RSSI
        Rat.GSM -> Level.RXLEV
    }

    fun levelName(rat: Rat): String = when (rat) {
        Rat.LTE, Rat.NR -> "RSRP"
        Rat.WCDMA -> "RSCP"
        Rat.CDMA, Rat.EVDO -> "RSSI"
        Rat.GSM -> "RxLev"
    }

    /** Name of the code that tells cells apart on one channel: PCI, PSC, PN, BSIC. */
    fun codeName(rat: Rat): String = when (rat) {
        Rat.LTE, Rat.NR -> "PCI"
        Rat.WCDMA -> "PSC"
        Rat.CDMA, Rat.EVDO -> "PN"
        Rat.GSM -> "BSIC"
    }

    fun channelName(rat: Rat): String = when (rat) {
        Rat.LTE -> "EARFCN"
        Rat.NR -> "ARFCN"
        Rat.WCDMA -> "UARFCN"
        Rat.CDMA, Rat.EVDO -> "CH"
        Rat.GSM -> "ARFCN"
    }

    fun identityName(rat: Rat): String = when (rat) {
        Rat.LTE -> "eNB"
        Rat.NR -> "NCI"
        Rat.CDMA, Rat.EVDO -> "BID"
        else -> "CID"
    }

    fun areaName(rat: Rat): String = when (rat) {
        Rat.LTE, Rat.NR -> "TAC"
        Rat.CDMA, Rat.EVDO -> "NID"
        else -> "LAC"
    }

    /** A level or ratio in whole units, with a true minus: "−94", "12". */
    fun number(value: Double?): String? = value?.takeIf { it.isFinite() }?.let {
        String.format(Locale.ROOT, "%.0f", it).let { text -> if (text == "-0") "0" else text }.replace('-', '−')
    }

    /** A distance: "850 m", "1.2 km", "14 km". */
    /** [about]: to a site whose place is approximate. */
    fun distance(metres: Double, about: Boolean): String = (if (about) "~" else "") + when {
        metres < 1_000 -> String.format(Locale.ROOT, "%.0f m", metres)
        metres < 10_000 -> String.format(Locale.ROOT, "%.1f km", metres / 1_000)
        else -> String.format(Locale.ROOT, "%.0f km", metres / 1_000)
    }

    /** A time in the phone's format (12- or 24-hour). */
    fun time(context: Context, at: Long): String = android.text.format.DateFormat.getTimeFormat(context).format(Date(at))

    /** Today as [time], another day as its date: "Nov 21". */
    fun moment(context: Context, at: Long): String =
        if (android.text.format.DateUtils.isToday(at)) time(context, at)
        else android.text.format.DateUtils.formatDateTime(context, at, android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_ABBREV_MONTH or android.text.format.DateUtils.FORMAT_NO_YEAR)

    /** True if the screen is on; widgets drawn with it off are unseen and cost the launcher a redraw. */
    fun screenOn(context: Context): Boolean = context.getSystemService(PowerManager::class.java)?.isInteractive != false
}
