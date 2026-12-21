package com.efira.app

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.contentcapture.ContentCaptureManager
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.efira.app.core.CellFiles
import com.efira.app.core.EnglishOnly
import com.efira.app.core.Settings
import com.efira.app.modem.CrashLog
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.log.ModemPlayer
import com.efira.app.speedtest.Scripts
import com.efira.app.speedtest.SpeedTests
import com.efira.app.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

/** Holds the app's long-lived objects, created once per process. */
class EfiraApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var services: Services
        private set

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(EnglishOnly.wrap(base))
        CrashLog.install(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        EnglishOnly.applyDefault()
    }

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate() {
        super.onCreate()
        EnglishOnly.applyDefault()
        // Content capture makes Compose walk the whole semantics tree on every changed frame. On the modem page, which
        // redraws with every reading, that cost about 13 % of the app's CPU on a Tensor G4. The app doesn't need it.
        ContentCaptureManager.isEnabled = false
        services = Services(this)
        CrashLog.start(this, services.modem, scope)
        // Android 12+ persists the app's night mode (it themes the launch screen); this only re-syncs it.
        services.settings.applyNightMode()
        com.efira.app.ui.settings.HiddenIds.attach(services.settings.hiddenIds, services.settings.hiddenIdsInScreenshots)
        services.updater.start()
        // OpenStreetMap tiles require an identifying User-Agent; Google imagery needs the map's signed headers.
        SingletonImageLoader.setSafe { context ->
            val agent = "Efira/${BuildConfig.VERSION_NAME} (Android)"
            val http = OkHttpClient.Builder().addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", agent).build()) }
                .apply { com.efira.app.map.OsmTileAgent.own?.let(::addInterceptor) }
                .addInterceptor(com.efira.app.map.GoogleImageryHeaders).build()
            ImageLoader.Builder(context).components { add(OkHttpNetworkFetcherFactory(callFactory = { http })) }.crossfade(true).build()
        }
    }

    class Services(app: EfiraApp) {
        val settings = Settings(app)
        /** Cell files (format: docs/cell-file.md), stored only on the phone. */
        val cellFiles = CellFiles(app, app.scope)
        val modem = ModemMonitor(app, settings, app.scope, cellFiles = cellFiles)
        val modemPlayer = ModemPlayer(modem, app.scope)
        val logSweep = com.efira.app.modem.log.LogSweep(modem, cellFiles, settings, app.scope)
        val speedTests = SpeedTests(app, modem, app.scope)
        val scripts = Scripts(app, modem, speedTests, app.scope)
        /**
         * Updates from efira.app, never downloaded or installed while a speed test or script runs. The hand-over closes
         * the modem log before a restart; the next log continues from it.
         */
        val updater = Updater(
            app, app.scope,
            autoDownload = { settings.autoUpdate.value },
            handOver = { release -> modem.handOver("the update to v${release.name} (${release.code})") },
            resume = { modem.resume() },
        ) {
            speedTests.state.value.running || scripts.state.value.running
        }
    }
}
