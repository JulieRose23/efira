package com.efira.app.ui.main

import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.efira.app.EfiraApp
import com.efira.app.core.MapVariant
import com.efira.app.map.LocationHalo
import com.efira.app.map.MapEngine
import com.efira.app.map.MapStyles
import com.efira.app.map.ModemLinks
import com.efira.app.modem.FileMatch
import com.efira.app.ui.components.LocalModalHost
import com.efira.app.ui.components.MODAL_SHADE
import com.efira.app.ui.components.ModalHost
import com.efira.app.ui.components.ModalHostLayer
import com.efira.app.ui.components.clearOfSides
import com.efira.app.ui.map.MapCreditsPopup
import com.efira.app.ui.map.MapCreditsState
import com.efira.app.ui.map.dismissCreditsOnOutsidePress
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.LocalGlass
import com.efira.app.ui.glass.glassSource
import com.efira.app.ui.modem.ModemMapHost
import com.efira.app.ui.modem.ModemScreen
import com.efira.app.ui.modem.ModemSection
import com.efira.app.ui.modem.NoMapNotice
import com.efira.app.ui.modem.rememberMapDrawable
import com.efira.app.ui.settings.SettingsScreen
import com.efira.app.ui.settings.coversBlur
import com.efira.app.ui.settings.coversShade
import com.efira.app.ui.settings.coversWhole
import com.efira.app.ui.theme.appColors
import com.efira.app.ui.modem.barAway

/**
 * The app's main screen. `onMapDarkness` reports whether the content under the status bar is dark: the map's darkness
 * on the map, else [darkTheme].
 */
@Composable
fun MainScreen(services: EfiraApp.Services, darkTheme: Boolean, onMapDarkness: (Boolean) -> Unit) {
    // Glass sources: the modem page, or the map in the map section.
    val glass = remember { GlassState() }
    val mapGlass = remember { GlassState() }
    val glassOn by services.settings.glass.collectAsStateWithLifecycle()
    glass.enabled = glassOn
    mapGlass.enabled = glassOn
    // Over Settings, glass blurs Settings with the section beneath showing through its tint, while shown or fading.
    val settingsGlass = remember { GlassState() }
    settingsGlass.enabled = glassOn
    settingsGlass.baseTint = appColors.glassPage.tint
    val modalHost = remember { ModalHost() }
    // Own screenshots (ui/shot)
    val shutter = com.efira.app.ui.shot.rememberShutter(services.settings)
    var fullScreen by remember { mutableStateOf(false) }
    val modemNav = com.efira.app.ui.modem.rememberModemNav()
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    // Status bar darkness of the section under Settings; Settings itself follows the app theme.
    var underDarkness by remember { mutableStateOf(darkTheme) }
    LaunchedEffect(settingsOpen, underDarkness, darkTheme) { onMapDarkness(if (settingsOpen) darkTheme else underDarkness) }
    androidx.compose.runtime.SideEffect { shutter.pagesDark = { if (settingsOpen) darkTheme else underDarkness } }
    val barAway = modemNav.barAway(services.settings)
    // Never hidden over Settings: the bar is the only way back.
    val navShift by animateFloatAsState(if (!settingsOpen && (fullScreen || barAway)) 1f else 0f, spring(dampingRatio = 0.85f, stiffness = 380f), label = "nav")
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val navBottom = maxOf(12.dp, bottomInset + 4.dp)
    // The pages' blur as last drawn (px), for the bars over identities in screenshots
    val pageBlur = remember { floatArrayOf(0f) }
    val modalBlur by animateFloatAsState(if (modalHost.anyVisible) 1f else 0f, tween(if (modalHost.anyVisible) 200 else 160), label = "modal-blur")

    // The map engine is created when its section first opens (or the map first stands beside the modem pages), then kept.
    val modemMap = modemNav.section == ModemSection.MAP
    val mapOnScreen = modemMap || modemNav.section == ModemSection.MODEM && modemNav.mapBeside
    val mapCredits = remember { MapCreditsState() }
    LaunchedEffect(modemMap) { mapCredits.close() }
    LaunchedEffect(modemNav) { modemNav.map = true }
    val sentLog by services.modemPlayer.sent.collectAsStateWithLifecycle()
    LaunchedEffect(sentLog) {
        if (!sentLog) return@LaunchedEffect
        modemNav.section = ModemSection.MODEM
        settingsOpen = false
        services.modemPlayer.sentShown()
    }
    val context = LocalContext.current
    val engineKept = remember { arrayOfNulls<MapEngine>(1) }
    val engine = engineKept[0] ?: if (mapOnScreen) MapEngine(context, services.settings.camera).also { engineKept[0] = it } else null
    val mapHost = remember(engine) { engine?.let { ModemMapHost(it, mapGlass).apply { fitWanted = true } } }
    // A file cell tapped on a modem page waits until the map exists.
    var fileWanted by remember { mutableStateOf<FileMatch?>(null) }
    LaunchedEffect(mapHost, fileWanted) {
        val host = mapHost ?: return@LaunchedEffect
        host.fileWanted = fileWanted ?: return@LaunchedEffect
        fileWanted = null
    }
    // Likewise for a collected cell and a file shown from Settings.
    var collectedWanted by remember { mutableStateOf<com.efira.app.core.CollectedCell?>(null) }
    LaunchedEffect(mapHost, collectedWanted) {
        val host = mapHost ?: return@LaunchedEffect
        host.collectedWanted = collectedWanted ?: return@LaunchedEffect
        collectedWanted = null
    }
    var fileShown by remember { mutableStateOf<com.efira.app.core.CellFiles.Entry?>(null) }
    LaunchedEffect(mapHost, fileShown) {
        val host = mapHost ?: return@LaunchedEffect
        host.fileShown = fileShown ?: return@LaunchedEffect
        fileShown = null
    }
    if (engine == null) LaunchedEffect(darkTheme) { underDarkness = darkTheme }
    // When a floor plan covers the map, the glass blurs the plan, not the hidden map.
    val overMap = mapHost?.glassOver
    // Content under these panels isn't visible, so screenshots need no ID covers there.
    DisposableEffect(glass, mapGlass, overMap) {
        com.efira.app.ui.settings.CoveredIds.glass = listOfNotNull(glass, mapGlass, overMap, settingsGlass)
        onDispose { com.efira.app.ui.settings.CoveredIds.glass = emptyList() }
    }
    // The bar and sheets blur Settings while it is open or fading out, otherwise the section beneath.
    val surfaceGlass = if (modemMap) overMap ?: mapGlass else glass
    val settingsShown = animateFloatAsState(if (settingsOpen) 1f else 0f, tween(if (settingsOpen) 180 else 140), label = "settings-glass")
    settingsGlass.shown = { settingsShown.value }
    settingsGlass.base = surfaceGlass
    val settingsLeave by remember { derivedStateOf { settingsShown.value > 0f } }
    val topGlass = if (settingsOpen || settingsLeave) settingsGlass else surfaceGlass

    CompositionLocalProvider(LocalGlass provides surfaceGlass, LocalModalHost provides modalHost) {
        Box(Modifier.fillMaxSize().background(appColors.background).dismissCreditsOnOutsidePress(mapCredits)) {
          Box(
            Modifier.fillMaxSize().graphicsLayer {
                // Blur under a screenshot (ui/shot)
                val radius = maxOf(4.dp.toPx() * modalBlur, com.efira.app.ui.shot.underShot(this, shutter))
                renderEffect = if (radius > 0.5f) BlurEffect(radius, radius, TileMode.Clamp) else null
                pageBlur[0] = radius
            }.coversBlur { pageBlur[0] }.coversShade { MODAL_SHADE * modalBlur },
          ) {
          // What the shutter captures; not the bar or sheets
          com.efira.app.ui.shot.ShotSource(shutter) {
            if (engine != null && mapHost != null) ModemOnlyMap(engine, mapHost, services, mapOnScreen, modemMap, mapGlass, modalHost.anyVisible, darkTheme) { underDarkness = it }
            // Map credits, under the map's panels and menus
            if (engine != null) {
                com.efira.app.ui.map.MapCreditsLine(engine, mapCredits, shown = mapOnScreen, inFront = mapOnScreen && !settingsOpen && !modalHost.anyVisible)
                com.efira.app.ui.map.MapCreditsButton(engine, mapCredits)
            }
            ModemScreen(
                services, pageGlass = glass, nav = modemNav, onFullScreen = { fullScreen = it }, backLeavesApp = true, mapHost = mapHost,
                onOpenFileSite = { found ->
                    fileWanted = found
                    modemNav.section = ModemSection.MAP
                },
                mapBeside = true,
            )
            CompositionLocalProvider(com.efira.app.ui.glass.LocalPageGlass provides settingsGlass) {
            AnimatedVisibility(settingsOpen, enter = fadeIn(tween(180)), exit = fadeOut(tween(140))) {
                // Here, not above: Back goes to the newest handler, and this one must be newer than the modem's own.
                androidx.activity.compose.BackHandler(settingsOpen) { settingsOpen = false }
                SettingsScreen(
                    services,
                    onShowFile = { entry ->
                        fileShown = entry
                        settingsOpen = false
                        modemNav.section = ModemSection.MAP
                    },
                    onCollected = { cell ->
                        collectedWanted = cell
                        settingsOpen = false
                        modemNav.section = ModemSection.MAP
                    },
                    modifier = coversWhole(),
                )
            }
            }
          }
            CompositionLocalProvider(LocalGlass provides com.efira.app.ui.shot.stillGlass(shutter, topGlass)) {
            FloatingNav(
                onModem = { modemNav.section = com.efira.app.ui.modem.ModemSection.MODEM },
                barBottom = navBottom,
                modemNav = modemNav,
                settingsActive = settingsOpen,
                onGear = { settingsOpen = !settingsOpen },
                onSection = { settingsOpen = false },
                shutter = shutter,
                gearDot = com.efira.app.ui.settings.updateWaits(services),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .clearOfSides()
                    .graphicsLayer {
                        translationY = navShift * 120.dp.toPx()
                        alpha = 1f - navShift
                    }
                    .coversWhole { navShift <= 0f },
            )
            }
            com.efira.app.ui.settings.ImportSheet(services)
            com.efira.app.ui.speedtest.AddScriptsSheet(services.scripts)
          }
            if (engine != null) CompositionLocalProvider(LocalGlass provides mapGlass) { MapCreditsPopup(mapCredits) }
            CompositionLocalProvider(LocalGlass provides topGlass) { ModalHostLayer(modalHost) }
            // Screenshot layer (ui/shot)
            com.efira.app.ui.shot.ShotLayer(shutter, barTop = navBottom + 42.dp)
        }
    }
}

/**
 * The modem map's view; ModemMapPage draws the track and sites. Renders only while [shown]: in its section ([full]) or
 * beside the modem pages; the status bar follows the map only in its section.
 */
@Composable
private fun ModemOnlyMap(
    engine: MapEngine,
    host: ModemMapHost,
    services: EfiraApp.Services,
    shown: Boolean,
    full: Boolean,
    glass: GlassState,
    behindSheet: Boolean,
    darkTheme: Boolean,
    onMapDarkness: (Boolean) -> Unit,
) {
    val settings = services.settings
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(engine, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> engine.start()
                Lifecycle.Event.ON_RESUME -> engine.resume()
                Lifecycle.Event.ON_PAUSE -> engine.pause()
                Lifecycle.Event.ON_STOP -> engine.stop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            engine.pause()
            engine.stop()
            engine.destroy()
        }
    }
    LaunchedEffect(engine, shown) { engine.setCovered(!shown) }
    // Requests location while the map is on screen, when it isn't requested all the time (Settings.locationAlways).
    com.efira.app.modem.MapOnScreen(shown)
    LaunchedEffect(engine, behindSheet) { engine.setBackground(behindSheet) }
    val mapStyle by settings.mapStyle.collectAsStateWithLifecycle()
    val mapVariant by settings.mapVariant.state.collectAsStateWithLifecycle()
    val satelliteLabels by settings.mapSatelliteLabels.state.collectAsStateWithLifecycle()
    val darkBase = if (!mapStyle.hasVariants || mapVariant == MapVariant.AUTO) darkTheme else mapVariant == MapVariant.DARK
    val darkMap = darkBase || MapStyles.isDarkImagery(mapStyle)
    LaunchedEffect(engine, mapStyle, darkBase, satelliteLabels) { engine.setStyle(mapStyle, darkBase, satelliteLabels && mapStyle.isSatellite) }
    LaunchedEffect(darkMap, darkTheme, full) { onMapDarkness(if (full) darkMap else darkTheme) }

    val watched = shown && services.modem.permitted
    val lines by settings.modemOnMap.state.collectAsStateWithLifecycle()
    LaunchedEffect(engine, watched, lines, lifecycle) {
        if (!watched) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { ModemLinks.follow(engine, services, lines = lines, slots = snapshotFlow { host.slots }) }
    }

    // Without Vulkan (see MapGpu) the map can't draw; a notice takes its place.
    if (rememberMapDrawable()) {
        // Own layer, so each new map frame redraws only here, not the whole screen.
        AndroidView(factory = { engine.view }, modifier = Modifier.fillMaxSize().graphicsLayer().glassSource(glass))
        LocationHalo(engine)
    } else {
        NoMapNotice(Modifier.fillMaxSize().glassSource(glass))
    }
}
