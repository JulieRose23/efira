package com.efira.app

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.splashscreen.SplashScreenViewProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.efira.app.modem.ModemState
import com.efira.app.modem.SimControl
import com.efira.app.core.EnglishOnly
import com.efira.app.ui.AppRoot
import com.efira.app.ui.settings.HiddenIds
import com.efira.app.ui.settings.ScreenshotCover
import com.efira.app.ui.settings.screenshotCover
import com.efira.app.ui.splash.EfiraSplash
import com.efira.app.ui.splash.SplashMotion
import com.efira.app.ui.splash.leave
import com.efira.app.update.UpdateStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The app's only activity; all UI is Jetpack Compose. */
class MainActivity : ComponentActivity() {
    private var ready = false
    /**
     * Launch animation: shown from the first frame of a fresh start, running from the hand-over or, if none comes (MIUI
     * removes its launch screen itself), shortly after the first frame. [splashRound] restarts it if a hand-over
     * arrives late.
     */
    private var splashUp by mutableStateOf(false)
    private var splashRunning by mutableStateOf(false)
    private var splashRound by mutableIntStateOf(0)
    /** The launch animation's exit progress, which the app settles under. Held here because [handOver] uses it too. */
    private val motion = SplashMotion()
    /**
     * True when the launch animation is off and Android's launch screen already shows the tilde (Android 13+, theme set
     * on an earlier start); that screen then animates out itself.
     */
    private var systemTilde = false
    /** True when that screen never handed over (MIUI removes it itself), so the app draws its own static tilde. */
    private var tildeFallback by mutableStateOf(false)
    /**
     * True once the modem page has a fresh reading with a serving cell (or a reason for none), or after a timeout. The
     * launch screen waits for it: early readings often lack a cell, and the first frame would draw no service.
     */
    private var modemReady by mutableStateOf(true)
    /** Install time of the current APK. Android resets the launch screen theme the app set on every install. */
    private val installedAt by lazy { runCatching { packageManager.getPackageInfo(packageName, 0).lastUpdateTime }.getOrDefault(0L) }
    private val splashPrefs by lazy { getSharedPreferences("splash", MODE_PRIVATE) }
    /** Covers cell IDs in screenshots, where the phone supports it. */
    private val cover by lazy { if (Build.VERSION.SDK_INT >= 31 && ScreenshotCover.supported) ScreenshotCover(this) else null }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(EnglishOnly.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        splash.setKeepOnScreenCondition { !ready || (systemTilde && !modemReady) }
        splash.setOnExitAnimationListener(::handOver)

        val app = application as EfiraApp
        val updater = app.services.updater
        // On a fresh start a downloaded update installs before the modem starts. If one has just installed and Android
        // is still compiling it, the app waits and opens on the compiled code.
        val updating = savedInstanceState == null && (updater.compilingAtLaunch() || updater.installAtLaunch())
        // A fresh start (not a rotation or a return from the background) begins a new modem log.
        if (savedInstanceState == null && !updating) app.services.modem.opened()
        if (savedInstanceState == null && !updating) openSentLog(intent)
        splashUp = savedInstanceState == null
        val splashAnimated = app.services.settings.splashAnimation.value
        if (splashUp && !updating) {
            modemReady = false
            val launchedAt = System.currentTimeMillis()
            val pageSlot = SimControl.dataSlot(this)
            lifecycleScope.launch {
                val from = SystemClock.uptimeMillis()
                val seen = withTimeoutOrNull(MODEM_WAIT_MS) { app.services.modem.state.first { it.worthShowing(launchedAt, pageSlot) } }
                Log.i(TAG, "the modem's page ${if (seen != null) "has a reading" else "has none yet"} after ${SystemClock.uptimeMillis() - from} ms")
                modemReady = true
            }
        }
        // Android's launch screen has the tilde only if its theme was set since the current APK was installed (Android
        // 13+); otherwise the app draws it.
        val tildeAsked = splashPrefs.getLong(KEY_TILDE_FOR, -1L) == installedAt
        systemTilde = splashUp && !splashAnimated && !updating && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && tildeAsked
        // Sets the launch screen theme for the next start; Android 13+ keeps it until the next install.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            lifecycleScope.launch {
                app.services.settings.splashAnimation.state.collect { on ->
                    runCatching {
                        splashScreen.setSplashScreenTheme(if (on) R.style.Theme_Efira_Starting else R.style.Theme_Efira_Starting_Tilde)
                        splashPrefs.edit().putLong(KEY_TILDE_FOR, if (on) -1L else installedAt).apply()
                    }
                }
            }
        }

        // FLAG_KEEP_SCREEN_ON only applies while the window is shown.
        lifecycleScope.launch {
            app.services.settings.keepScreenOn.state.collect { on ->
                if (on) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        setContent {
            val status by updater.status.collectAsStateWithLifecycle()
            // Held until Android replaces the app; opens anyway if the install fails or hangs.
            var held by remember { mutableStateOf(updating) }
            LaunchedEffect(status) { if (held && status !is UpdateStatus.Installing) held = false }
            LaunchedEffect(Unit) {
                if (!updating) return@LaunchedEffect
                ready = true
                delay(UPDATE_WAIT_MS)
                held = false
            }
            LaunchedEffect(held) { if (updating && !held) app.services.modem.opened() }
            LaunchedEffect(Unit) {
                if (!splashUp) return@LaunchedEffect
                if (systemTilde) snapshotFlow { modemReady }.first { it }
                withFrameNanos { }
                // The first frame after that wait draws the whole modem page, so Android's screen hands over later.
                delay(if (systemTilde) TILDE_HANDOVER_WAIT_MS else HANDOVER_WAIT_MS)
                if (!splashRunning) {
                    Log.i(TAG, "no launch screen handed over: the animation starts by itself")
                    if (systemTilde) tildeFallback = true
                    splashRunning = true
                }
            }

            val pages = cover?.let { Modifier.screenshotCover(it) { if ((splashUp || held) && (!systemTilde || tildeFallback)) 1f - motion.exit else 0f } } ?: Modifier
            Box(Modifier.fillMaxSize().then(pages)) {
                if (!held) {
                    Box(
                        Modifier.fillMaxSize().graphicsLayer {
                            val s = if (splashUp) motion.pageScale else 1f
                            scaleX = s
                            scaleY = s
                        },
                    ) {
                        // Overscroll stretch moves text without reporting where, so screenshot covers would lag behind.
                        val overscroll = LocalOverscrollFactory.current.takeUnless { cover != null && HiddenIds.inScreenshots }
                        CompositionLocalProvider(LocalOverscrollFactory provides overscroll) {
                            AppRoot(
                                services = app.services,
                                launched = !splashUp,
                                onBars = { darkContent ->
                                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                                    controller.isAppearanceLightStatusBars = !darkContent
                                    controller.isAppearanceLightNavigationBars = !darkContent
                                },
                                onReady = { ready = true },
                            )
                        }
                    }
                }
                if ((splashUp || held) && (!systemTilde || tildeFallback)) {
                    val caption = (status as? UpdateStatus.Installing)?.takeIf { held }?.let { getString(R.string.update_installing_at_launch, it.release.label) }
                    key(splashRound) {
                        EfiraSplash(motion, splashRunning || held, caption, hold = held || !modemReady, animated = splashAnimated, onDone = {
                            splashUp = false
                        })
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        com.efira.app.modem.AppFront.focused = hasFocus
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openSentLog(intent)
    }

    /**
     * Opens a modem log (.mlog), a settings or scripts file (.json), or an efira.app link to one, sent by another app.
     * Returns false for anything else.
     */
    private fun openSentLog(intent: Intent?): Boolean {
        val uri = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return false
        com.efira.app.links.MlogLink.incoming(intent)?.let { incoming ->
            openSiteLog(incoming)
            return true
        }
        com.efira.app.links.ShareLink.target(uri)?.let { target ->
            openShareLink(target)
            return true
        }
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        val services = (application as EfiraApp).services
        // JSON is a settings or scripts file, not a log.
        com.efira.app.ui.speedtest.sentJson(this, uri, intent.type)?.let { text ->
            openSharedJson(text)
            return true
        }
        com.efira.app.ui.modem.openSentLog(this, services, uri)
        return true
    }

    private fun openSharedJson(text: String) {
        val file = com.efira.app.core.SettingsFile.parse(text)
        when {
            file != null -> com.efira.app.core.SettingsFile.incoming.value = file
            com.efira.app.ui.speedtest.openSentScripts((application as EfiraApp).services.scripts, text) -> Unit
            else -> android.widget.Toast.makeText(this, R.string.settings_file_file_bad, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Fetches a log handed over by efira.app/viewer (efira://mlog/… with the page's token) and opens it like a sent
     * log, keeping a copy among the received logs.
     */
    private fun openSiteLog(incoming: com.efira.app.links.MlogLink.Incoming) {
        val app = applicationContext
        val services = (application as EfiraApp).services
        val player = services.modemPlayer
        android.widget.Toast.makeText(app, R.string.mlog_link_opening, android.widget.Toast.LENGTH_SHORT).show()
        player.openSent({ failure -> android.widget.Toast.makeText(app, com.efira.app.ui.modem.logFailure(app, failure), android.widget.Toast.LENGTH_LONG).show() }) {
            val folder = java.io.File(cacheDir, "mlog-in").apply { deleteRecursively() }
            try {
                val fetched = com.efira.app.links.MlogLink.fetch(app, incoming, folder)
                services.modem.logs.imported(android.net.Uri.fromFile(fetched), keep = player.cursor.value?.log)
            } finally {
                folder.deleteRecursively()
            }
        }
    }

    /** Fetches a settings or scripts link (efira.app/settings/<id>, /scripts/<id>) and shows it like a file. */
    private fun openShareLink(target: com.efira.app.links.ShareLink.Target) {
        val app = applicationContext
        android.widget.Toast.makeText(app, R.string.settings_file_link_opening, android.widget.Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.efira.app.links.ShareLink.fetch(target) } }
                .onSuccess(::openSharedJson)
                .onFailure { android.widget.Toast.makeText(app, getString(R.string.settings_file_link_open_failed, it.message ?: it.javaClass.simpleName), android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as EfiraApp).services.updater.appOpened()
        cover?.start()
    }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        cover?.entered()
    }

    override fun onStop() {
        com.efira.app.modem.AppFront.focused = false
        cover?.stop()
        (application as EfiraApp).services.updater.appHidden()
        super.onStop()
    }

    override fun onDestroy() {
        // Finishing for good: a downloaded update may install once the app is idle.
        if (isFinishing && !isChangingConfigurations) (application as EfiraApp).services.updater.appClosed()
        super.onDestroy()
    }

    /**
     * Called when Android's launch screen hands over: the launch animation starts, and Android's screen fades out a
     * couple of frames later, once the animation's first frame is up.
     */
    private fun handOver(provider: SplashScreenViewProvider) {
        // Animation off: Android's own tilde screen gets the app's exit motion.
        if (systemTilde && !tildeFallback) {
            splashRunning = true
            motion.leave(provider.view, runCatching { provider.iconView }.getOrNull()) {
                provider.remove()
                splashUp = false
            }
            return
        }
        if (splashRunning) splashRound++
        splashRunning = true
        provider.view.animate().alpha(0f).setStartDelay(48).setDuration(90).withEndAction(provider::remove).start()
    }

    private companion object {
        const val TAG = "EfiraSplash"
        /** Android's launch screen hands over within a frame or two of the app's first frame, or not at all. */
        const val HANDOVER_WAIT_MS = 350L
        /** The same for Android's tilde screen, which hands over only after the modem page's first frame. */
        const val TILDE_HANDOVER_WAIT_MS = 1_500L
        /** Longest the launch screen waits for the modem's first real reading, counted from the start. */
        const val MODEM_WAIT_MS = 2_500L
        /** The install ([installedAt]) in which the tilde launch screen was last set; -1 means the animation's. */
        const val KEY_TILDE_FOR = "tildeFor"
        /** A launch-time install that hasn't replaced the app by then has failed, and the app opens. */
        const val UPDATE_WAIT_MS = 45_000L
    }
}

/**
 * True if the modem page can open on this state: a blocking reason (no SIM, no permission…), or a reading taken [since]
 * the start with a serving cell on the page's SIM ([slot], the data SIM; else the first SIM).
 */
private fun ModemState.worthShowing(since: Long, slot: Int?): Boolean = when {
    waiting -> false
    blocked != null -> true
    takenAt < since -> false
    else -> sims.isEmpty() || (sims.firstOrNull { it.sim.slot == slot } ?: sims.first()).primary != null
}
