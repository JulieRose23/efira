package com.efira.app.ui.modem

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootShell
import com.efira.app.modem.shizuku.ShizukuAccess
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.clearOfSides
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.DescriptionStyle
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Permissions and access the modem reading needs, in request order. */
internal enum class ModemAccess(@DrawableRes val icon: Int, @StringRes val title: Int, @StringRes val text: Int) {
    /** Android lists nearby cells only to apps with precise location; the map track needs it too. */
    LOCATION(R.drawable.ic_location, R.string.modem_access_location, R.string.modem_access_location_text),
    /** SIMs, their operators and networks. */
    PHONE(R.drawable.ic_sim, R.string.modem_access_phone, R.string.modem_access_phone_text),
    /** Background reading posts a notification (a runtime permission from Android 13). */
    NOTIFICATIONS(R.drawable.ic_notification, R.string.modem_access_notifications, R.string.modem_access_notifications_text),
    /** Battery optimisation off: Xiaomi, Samsung and other battery savers stop reading with the screen off. */
    BATTERY(R.drawable.ic_battery, R.string.modem_access_battery, R.string.modem_access_battery_text),
    /** The modem's own diagnostics through `su` (Magisk, KernelSU, APatch); also requested at app start. */
    ROOT(R.drawable.ic_unlock, R.string.modem_access_root, R.string.modem_access_root_text),
    /** Without root: Android's shell through Shizuku, for more modem data and for forcing. */
    SHIZUKU(R.drawable.ic_chip, R.string.modem_access_shizuku, R.string.modem_access_shizuku_text);

    /** Android permissions and the battery exemption, requested at first start. */
    val android: Boolean get() = this != ROOT && this != SHIZUKU

    /** The Android permissions to request, the decisive one first; empty for the battery (asked separately). */
    val permissions: Array<String>
        get() = when (this) {
            // Android 12+ grants precise location only together with approximate.
            LOCATION -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            PHONE -> arrayOf(Manifest.permission.READ_PHONE_STATE)
            NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
            BATTERY, ROOT, SHIZUKU -> emptyArray()
        }

    fun granted(context: Context): Boolean = when (this) {
        BATTERY -> context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) != false
        ROOT -> RootShell.access.value == RootAccess.GRANTED
        SHIZUKU -> ShizukuAccess.allowed()
        // Approximate location alone shows no cells; precise is what counts.
        else -> permissions.take(1).all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }

    /** Present on this phone: root has a `su`, or Shizuku's app is installed. */
    fun found(context: Context): Boolean = when (this) {
        ROOT -> RootShell.access.value != RootAccess.NO_SU
        SHIZUKU -> ShizukuAccess.managerVersion(context) != null
        else -> true
    }

    /**
     * Root supersedes Shizuku (not needed or requested once root is granted), except on MediaTek: the helper's AT
     * channel reaches only the main SIM, so the other SIM goes through Shizuku.
     */
    fun needed(): Boolean = this != SHIZUKU || RootShell.access.value != RootAccess.GRANTED || com.efira.app.modem.mtk.MediatekSource.likely()

    /** Requestable now: Shizuku only while it runs, and only without root. */
    fun askable(context: Context): Boolean = found(context) && needed() && (this != SHIZUKU || ShizukuAccess.running())

    companion object {
        /** Entries for this phone: the notification permission exists from Android 13. */
        fun listed(): List<ModemAccess> = entries.filter { it != NOTIFICATIONS || Build.VERSION.SDK_INT >= 33 }

        /** Whether anything is left to request; the battery only if never asked (it is often left on deliberately). */
        fun missing(context: Context, batteryAsked: Boolean): Boolean =
            listed().any { it.android && !it.granted(context) && (it != BATTERY || !batteryAsked) }
    }
}

@Composable
internal fun ModemAccessPage(services: EfiraApp.Services, onDone: () -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val listed = remember { ModemAccess.listed() }
    // Re-read after each answer and when the app returns (from its settings too).
    var reads by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { reads++ }
    // Root's answer as it arrives (requested at app start), and Shizuku starting or stopping meanwhile.
    val root by services.modem.rootAccess.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        val unwatch = ShizukuAccess.watch { reads++ }
        onDispose { unwatch() }
    }
    val granted = remember(reads, root) { listed.filter { it.granted(context) }.toSet() }
    val found = remember(reads, root) { listed.filter { it.found(context) }.toSet() }
    val askable = remember(reads, root) { listed.filter { it.askable(context) }.toSet() }
    // Requested here already: once Android stops asking, the row opens the app settings instead.
    var asked by remember { mutableStateOf(emptySet<ModemAccess>()) }
    // Requesting everything missing in turn, each after the previous answer.
    var walking by remember { mutableStateOf(false) }
    var answers by remember { mutableIntStateOf(0) }
    var leaving by remember { mutableStateOf(false) }
    val runtime = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        reads++
        answers++
    }
    val battery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        reads++
        answers++
    }

    @SuppressLint("BatteryLife") // a drive-test tool: background reading is its purpose
    fun ask(access: ModemAccess) {
        asked = asked + access
        if (access == ModemAccess.ROOT || access == ModemAccess.SHIZUKU) {
            scope.launch {
                if (access == ModemAccess.ROOT) {
                    withContext(Dispatchers.IO) {
                        // Denied before: request again, and restart the readings to pick up root once granted.
                        if (RootShell.access.value == RootAccess.DENIED) services.modem.recheckRoot()
                        RootShell.ask()
                    }
                } else {
                    runCatching { ShizukuAccess.ask() }
                }
                reads++
                answers++
            }
            return
        }
        val launched = if (access == ModemAccess.BATTERY) {
            services.settings.modemBatteryAsked.set(true)
            runCatching { battery.launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))) }
        } else {
            runCatching { runtime.launch(access.permissions) }
        }
        // This phone has no such request: move on to the next.
        if (launched.isFailure) answers++
    }

    fun openSettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** Opens Shizuku's app: to start it, or to grant access there once Shizuku stops prompting. */
    fun openShizuku() {
        runCatching { context.packageManager.getLaunchIntentForPackage(ShizukuAccess.PACKAGE)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    fun leave() {
        if (leaving) return
        leaving = true
        onDone()
    }

    /** Android stops asking: denied twice, or denied for good. */
    fun refused(access: ModemAccess): Boolean =
        access.permissions.isNotEmpty() && access in asked && access !in granted &&
            activity?.let { screen -> access.permissions.none { screen.shouldShowRequestPermissionRationale(it) } } == true

    LaunchedEffect(walking, answers) {
        if (!walking) return@LaunchedEffect
        val next = listed.firstOrNull { it !in asked && !it.granted(context) && it.askable(context) }
        if (next != null) {
            ask(next)
        } else {
            walking = false
            // Everything granted: close shortly after.
            if (listed.all { it.granted(context) || !it.found(context) || !it.needed() }) scope.launch {
                delay(DONE_PAUSE_MS)
                leave()
            }
        }
    }
    BackHandler { leave() }

    val unasked = listed.any { it !in granted && it !in asked && it in askable }
    Column(Modifier.fillMaxSize().background(colors.background).clearOfSides().windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Vertical))) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
            Spacer(Modifier.height(50.dp))
            Text(stringResource(R.string.modem_access_title), style = AppType.xxl, color = colors.foreground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            Text(
                stringResource(R.string.modem_access_text, stringResource(R.string.app_name)),
                style = AppType.sm, color = colors.mutedForeground, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 8.dp, end = 8.dp),
            )
            Spacer(Modifier.height(32.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (access in listed) {
                    val running = access in askable
                    val status = when {
                        access in granted -> AccessStatus.ALLOWED
                        !access.needed() -> AccessStatus.NOT_NEEDED
                        access !in found -> AccessStatus.NOT_FOUND
                        !running -> AccessStatus.NOT_RUNNING
                        else -> AccessStatus.WAITING
                    }
                    val tap = when {
                        walking || status == AccessStatus.ALLOWED || status == AccessStatus.NOT_FOUND || status == AccessStatus.NOT_NEEDED -> null
                        // Shizuku stopped, or no longer prompting: its own app starts it and grants access.
                        access == ModemAccess.SHIZUKU && (!running || access in asked) -> ::openShizuku
                        refused(access) -> ::openSettings
                        else -> { { ask(access) } }
                    }
                    AccessRow(access, status, tap)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val wide = PaddingValues(horizontal = 32.dp)
            if (unasked) {
                AppButton(stringResource(R.string.modem_access_allow), { walking = true }, Modifier.widthIn(min = 160.dp), height = 40.dp, enabled = !walking, contentPadding = wide)
                AppButton(stringResource(R.string.modem_access_later), ::leave, Modifier.padding(top = 6.dp), kind = ButtonKind.GHOST, height = 36.dp, contentPadding = wide)
            } else {
                AppButton(stringResource(R.string.modem_access_continue), ::leave, Modifier.widthIn(min = 160.dp), height = 40.dp, contentPadding = wide)
            }
        }
    }
}

/** A row's state: granted, pending, or (root, Shizuku) absent, not running, or Shizuku not needed with root. */
private enum class AccessStatus { ALLOWED, WAITING, NOT_FOUND, NOT_RUNNING, NOT_NEEDED }

@Composable
private fun AccessRow(access: ModemAccess, status: AccessStatus, onClick: (() -> Unit)?) {
    val colors = appColors
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.pressable(onClick, shape = shape, pressedScale = 0.98f) else Modifier)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val allowed = status == AccessStatus.ALLOWED
        val wash by animateColorAsState(if (allowed) colors.primary.copy(alpha = 0.15f) else colors.muted, tween(300), label = "tile")
        val ink by animateColorAsState(if (allowed) colors.primary else colors.mutedForeground, tween(300), label = "ink")
        Box(Modifier.size(44.dp).background(wash, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
            AppIcon(access.icon, tint = ink, size = 22.dp)
        }
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(stringResource(access.title), style = AppType.smSemibold, color = colors.foreground)
            Text(stringResource(access.text), style = DescriptionStyle, color = colors.mutedForeground, modifier = Modifier.padding(top = 2.dp))
        }
        when (status) {
            AccessStatus.ALLOWED -> AppIcon(R.drawable.ic_check_circle, tint = colors.emerald, size = 22.dp, description = stringResource(R.string.modem_access_granted))
            AccessStatus.WAITING -> AppIcon(R.drawable.ic_dashed_circle, tint = colors.mutedForeground.copy(alpha = 0.6f), size = 22.dp)
            AccessStatus.NOT_FOUND, AccessStatus.NOT_RUNNING, AccessStatus.NOT_NEEDED -> Text(
                stringResource(
                    when (status) {
                        AccessStatus.NOT_FOUND -> R.string.modem_access_not_found
                        AccessStatus.NOT_RUNNING -> R.string.modem_access_not_running
                        else -> R.string.modem_access_not_needed
                    },
                ),
                style = AppType.xsMedium, color = colors.mutedForeground, maxLines = 1,
                modifier = Modifier.border(1.dp, colors.mutedForeground.copy(alpha = 0.45f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

/** Pause after everything is granted before the page closes. */
private const val DONE_PAUSE_MS = 700L
