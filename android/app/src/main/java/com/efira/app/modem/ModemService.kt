package com.efira.app.modem

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.efira.app.MainActivity
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.core.EnglishOnly
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Foreground service that keeps reading the modem in the background once the modem page has been opened, so the log
 * goes on and the root helpers stay up between visits. Runs until [ACTION_STOP] or task removal.
 */
class ModemService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    @Volatile
    private var shown = ""
    @Volatile
    private var shownAt = 0L

    /** The notification names a cell (not yet at the start). */
    private var shownCell = false
    private var awake: PowerManager.WakeLock? = null
    /** The foreground service type the service runs with now; see [type]. */
    private var applied = 0

    private val monitor: ModemMonitor get() = (application as EfiraApp).services.modem

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(EnglishOnly.wrap(newBase))
    }

    @SuppressLint("WakelockTimeout") // held while the service runs; end() and onDestroy() release it
    override fun onCreate() {
        super.onCreate()
        channel()
        applied = type()
        ServiceCompat.startForeground(this, NOTIFICATION, notification(getString(R.string.modem_service_reading), null), applied)
        // A partial wake lock while reading: with the screen off the CPU would sleep between readings and leave gaps in
        // the log. A foreground service's wake lock holds in Doze too.
        awake = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "efira:modem")
            ?.apply { setReferenceCounted(false); acquire() }
        monitor.resume()
        // The monitor reads only while its state is collected. Off the main thread: the notification text is built for
        // every reading.
        watching = scope.launch(Dispatchers.Default) { monitor.state.collect(::show) }
        scope.launch(Dispatchers.Default) { com.efira.app.widget.ModemWidgets.follow(this@ModemService, (application as EfiraApp).services) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            end()
            runCatching { getSystemService(ActivityManager::class.java)?.appTasks?.forEach { it.finishAndRemoveTask() } }
            return START_NOT_STICKY
        }
        retype()
        // Runs the widget's speed test here, with the modem read meanwhile, so the result carries the cell.
        if (intent?.action == ACTION_SPEED_TEST) (application as EfiraApp).services.speedTests.startOnce()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Install a downloaded update now; the launcher kills the process shortly.
        (application as EfiraApp).services.updater.taskRemoved()
        end()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        sleep()
        scope.cancel()
        com.efira.app.widget.ModemWidgets.stopped(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun end() {
        watching?.cancel()
        monitor.halt()
        sleep()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * The foreground service type that keeps location in the background along with the readings (it goes into the log
     * with them). Android 14 and later take location only while a location permission is granted, so it's added then.
     * Android 10–13 check no permission for it, and without it they hand no location to a service in the background:
     * 0 there means "no type", not the manifest's.
     */
    private fun type(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
            val located = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or (if (located) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        }
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        else -> 0
    }

    /**
     * Takes location in once it was granted after the service started (Android 14+): each [start] comes here. Android
     * allows that only with the app in front; otherwise the service keeps its type until the next start.
     */
    private fun retype() {
        val type = type()
        if (type == applied) return
        runCatching { ServiceCompat.startForeground(this, NOTIFICATION, notification(getString(R.string.modem_service_reading), null), type) }
            .onSuccess {
                applied = type
                // The next reading puts the cell back into the notification.
                shown = ""
                shownAt = 0L
            }
    }

    /** Releases the wake lock once nothing is read any more. */
    private fun sleep() {
        awake?.takeIf { it.isHeld }?.release()
        awake = null
    }

    /**
     * Updates the notification from [state]: at most every [UPDATE_MS], only on change, and only with the screen on (each
     * update makes SystemUI redraw it). With the app in front ([AppFront]) it can't be seen and is only kept from growing
     * old ([FRONT_MS]); levels that only waver ([wavers]) wait for [WAVER_MS]. It follows the mobile-data SIM even while
     * that has no cell, so the SIMs don't swap places.
     */
    private fun show(state: ModemState) {
        val now = System.currentTimeMillis()
        if (now - shownAt < if (AppFront.focused && shownCell) FRONT_MS else UPDATE_MS) return
        if (getSystemService(PowerManager::class.java)?.isInteractive == false) return
        val data = dataSlot()
        val sim = state.sims.firstOrNull { it.sim.slot == data }
            ?: state.sims.firstOrNull { it.primary != null } ?: state.sims.firstOrNull()
        val title = sim?.let(::simTitle)?.ifEmpty { null }
            ?: getString(if (state.waiting) R.string.modem_service_reading else R.string.modem_no_service_title)
        val text = sim?.let(::cellLine)
        // Log run time in whole minutes (Android's own chronometer would show seconds).
        val runs = monitor.session.value?.meta?.startedAt?.takeIf { it > 0 }?.let { logTime(now - it) }
        val which = sim?.takeIf { state.sims.size > 1 }?.let { getString(R.string.modem_sim, it.sim.slot + 1) }
        val head = listOfNotNull(which, runs).joinToString(" · ").ifEmpty { null }
        val others = state.sims.filter { it !== sim }.sortedBy { it.sim.slot }.map { other ->
            listOfNotNull(getString(R.string.modem_sim, other.sim.slot + 1), simTitle(other).ifEmpty { null }).joinToString(" · ") to cellLine(other)
        }
        val line = "$title|$text|$head|$others"
        if (line == shown || now - shownAt < WAVER_MS && wavers(shown, line)) return
        shown = line
        shownAt = now
        shownCell = text != null
        val expanded = others.takeIf { it.isNotEmpty() }?.let { rest ->
            android.text.SpannableStringBuilder().apply {
                text?.let { append(it) }
                for ((name, cell) in rest) {
                    if (isNotEmpty()) append('\n')
                    val from = length
                    append(name)
                    setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), from, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    cell?.let { append('\n').append(it) }
                }
            }
        }
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION, notification(title, text, head, expanded)) }
    }

    /** A SIM's technology and network, "LTE · FONIC"; just the network while it has no service. */
    private fun simTitle(sim: ResolvedSim): String =
        listOfNotNull(sim.sim.mode.takeIf { it != NetworkMode.NONE }?.label, sim.operator?.title ?: sim.sim.carrier.ifEmpty { null }).joinToString(" · ")

    /** The SIM's cell, "B3 1600 / 72 · −102 dBm · SINR 7" (plus the NR leg next to LTE); "No service" without one. */
    private fun cellLine(sim: ResolvedSim): String? {
        val cell = sim.primary?.cell ?: return getString(R.string.modem_no_service_title).takeIf { sim.sim.mode == NetworkMode.NONE }
        return buildList {
            add(listOfNotNull(cell.bandName, cell.arfcn?.let { arfcn -> cell.pci?.let { "$arfcn / $it" } ?: "$arfcn" }).joinToString(" "))
            cell.rsrp?.let { add(String.format(Locale.ROOT, "%.0f dBm", it)) }
            cell.sinr?.let { add(String.format(Locale.ROOT, "SINR %.0f", it)) }
            sim.secondary.firstOrNull { it.cell.rat == Rat.NR }?.cell?.let { nr -> add(listOfNotNull(nr.bandName, nr.rsrp?.let { String.format(Locale.ROOT, "%.0f dBm", it) }).joinToString(" ")) }
        }.joinToString(" · ").replace('-', '\u2212')
    }

    /** Slot of the mobile-data SIM, asked of Android at most every [DATA_SLOT_MS] (readings come twice a second). */
    private fun dataSlot(): Int? {
        val now = System.currentTimeMillis()
        if (now - dataSlotAt > DATA_SLOT_MS) {
            dataSlotAt = now
            dataSlotNow = runCatching { SimControl.dataSlot(this) }.getOrNull()
        }
        return dataSlotNow
    }
    private var dataSlotNow: Int? = null
    private var dataSlotAt = 0L

    /** How long a log has run, in whole minutes: "25 min", "1 h 5 min". */
    private fun logTime(ms: Long): String {
        val minutes = (ms / 60_000).coerceAtLeast(0)
        return if (minutes < 60) getString(R.string.modem_service_minutes, minutes) else getString(R.string.modem_service_hours, minutes / 60, minutes % 60)
    }

    /**
     * Builds the notification. [head] is the subtext (which SIM, log run time); [expanded] is the big text shown
     * instead of [text].
     */
    private fun notification(title: String, text: String?, head: String? = null, expanded: CharSequence? = null): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ModemService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_signal_full)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, getString(R.string.modem_service_stop), stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setSubText(head)
            .apply { if (expanded != null) setStyle(NotificationCompat.BigTextStyle().bigText(expanded)) }
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun channel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.modem_service_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    companion object {
        private const val CHANNEL = "modem"
        private const val NOTIFICATION = 7
        private const val UPDATE_MS = 2_000L
        private const val FRONT_MS = 30_000L

        /** Levels within [WAVER_DB] of those shown are a standing phone's noise, and are redrawn this rarely. */
        private const val WAVER_MS = 10_000L
        private const val WAVER_DB = 2
        private val NUMBER = Regex("""\d+""")

        /** Whether [now] differs from [before] only in numbers, and each by [WAVER_DB] at most. */
        internal fun wavers(before: String, now: String): Boolean {
            if (NUMBER.replace(before, "#") != NUMBER.replace(now, "#")) return false
            val old = NUMBER.findAll(before).map { it.value }.toList()
            val new = NUMBER.findAll(now).map { it.value }.toList()
            return old.indices.all { index ->
                old[index] == new[index] || old[index].length <= 3 && new[index].length <= 3 && kotlin.math.abs(old[index].toInt() - new[index].toInt()) <= WAVER_DB
            }
        }
        private const val DATA_SLOT_MS = 5_000L
        /** Stops reading; sent by the notification and the log widget. */
        internal const val ACTION_STOP = "com.efira.app.modem.STOP"

        /** Sent by the speed test widget: starts the service if needed, and a speed test. */
        internal const val ACTION_SPEED_TEST = "com.efira.app.modem.SPEED_TEST"

        /**
         * Same as [ACTION_STOP]: reading and its log end (the next start begins a new log), the root helpers quit, and
         * the app closes.
         */
        fun exit(context: Context) {
            (context.applicationContext as EfiraApp).services.modem.halt()
            runCatching { context.stopService(Intent(context, ModemService::class.java)) }
            runCatching { context.getSystemService(ActivityManager::class.java)?.appTasks?.forEach { it.finishAndRemoveTask() } }
        }

        /**
         * Starts background reading once the modem page opens; repeat calls only take in a location permission granted
         * since.
         */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, ModemService::class.java)) }
        }
    }
}
