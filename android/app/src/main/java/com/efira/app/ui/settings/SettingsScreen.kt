package com.efira.app.ui.settings

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.core.CellFiles
import com.efira.app.core.ThemeMode
import com.efira.app.ui.components.clearOfSides
import com.efira.app.ui.modem.readingWidth
import com.efira.app.ui.files.FilesSettingsGroup
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.glassPage
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * App-wide settings page, with SettingsFooter at the bottom; [onShowFile] shows a cell file on the map,
 * [onCollected] a collected cell's site.
 */
@Composable
fun SettingsScreen(services: EfiraApp.Services, onShowFile: (CellFiles.Entry) -> Unit, onCollected: (com.efira.app.core.CollectedCell) -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val settings = services.settings
    val theme by settings.theme.collectAsStateWithLifecycle()
    val glassOn by settings.glass.collectAsStateWithLifecycle()
    val splashOn by settings.splashAnimation.state.collectAsStateWithLifecycle()
    val barButtonRight by settings.barButtonRight.state.collectAsStateWithLifecycle()
    val dimStale by settings.modemDimStale.state.collectAsStateWithLifecycle()
    val locationAlways by settings.locationAlways.state.collectAsStateWithLifecycle()
    val keepScreenOn by settings.keepScreenOn.state.collectAsStateWithLifecycle()
    val shotButton by settings.screenshotButton.state.collectAsStateWithLifecycle()
    val shotCaption by settings.screenshotCaption.state.collectAsStateWithLifecycle()
    val shotFullPage by settings.screenshotFullPage.state.collectAsStateWithLifecycle()
    val shotTrim by settings.screenshotTrim.state.collectAsStateWithLifecycle()
    val diagMemoryDevice by settings.modemDiagMemoryDevice.state.collectAsStateWithLifecycle()
    val rawDiag by settings.modemRawDiag.state.collectAsStateWithLifecycle()
    val menuOverPort by settings.shannonMenuOverPort.state.collectAsStateWithLifecycle()
    // Phones without the vendor's engineering interface; on a Pixel only in a debug build.
    val menuPortOffered = remember { com.efira.app.modem.sec.ShannonForcing.portOffered }
    // Modem family as ModemMonitor reads it; it changes once if UNISOC is ruled out.
    val family by services.modem.family.collectAsStateWithLifecycle()
    val shannon = family == com.efira.app.modem.SourceKind.SHANNON
    val unisoc = family == com.efira.app.modem.SourceKind.UNISOC
    val qualcomm = family == com.efira.app.modem.SourceKind.QUALCOMM
    // A Pixel's MediaTek modem has no log the helper can read, so there is nothing to record.
    val mediatekModem = family == com.efira.app.modem.SourceKind.MEDIATEK
    val mediatek = remember(mediatekModem) { mediatekModem && !com.efira.app.modem.mtk.MediatekSource.onTensor() }
    val modemState by services.modem.state.collectAsStateWithLifecycle()
    val samsungWindowOffered = remember { services.modem.samsungWindow.available() } && modemState.source?.rooted != true
    val lines by settings.modemOnMap.state.collectAsStateWithLifecycle()
    val keptFiles by services.cellFiles.layers.collectAsStateWithLifecycle()
    val themeFade = LocalThemeFade.current
    val activity = LocalActivity.current
    // Room for the floating bar.
    val barRoom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 90.dp

    Box(
        modifier
            .fillMaxSize()
            .glassPage(colors.glassPage)
            // Consumes taps on empty space: the modem page underneath would hide the floating bar on them.
            .pointerInput(Unit) { detectTapGestures() },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .verticalScroll(rememberScrollState())
                .clearOfSides()
                .readingWidth()
                .padding(horizontal = 12.dp),
        ) {
            Text(stringResource(R.string.set_title), style = AppType.xxl, color = colors.foreground, modifier = Modifier.padding(top = 20.dp, bottom = 16.dp, start = 4.dp))

            Column(verticalArrangement = Arrangement.spacedBy(28.dp)) {
                SettingsGroup(stringResource(R.string.set_group_appearance)) {
                    StackedRow(stringResource(R.string.set_theme), plain(stringResource(R.string.set_theme_hint))) {
                        Segmented(
                            listOf(
                                Segment(ThemeMode.SYSTEM, stringResource(R.string.set_theme_system), R.drawable.ic_phone),
                                Segment(ThemeMode.LIGHT, stringResource(R.string.set_theme_light), R.drawable.ic_sun),
                                Segment(ThemeMode.DARK, stringResource(R.string.set_theme_dark), R.drawable.ic_moon),
                            ),
                            theme,
                            { picked ->
                                // A snapshot of the old screen fades out over the new theme, only on an actual change.
                                if (themeFade != null && picked != theme) themeFade.change(activity?.window) { settings.setTheme(picked) }
                                else settings.setTheme(picked)
                            },
                        )
                    }
                    if (GlassState.supported) {
                        SwitchRow(stringResource(R.string.set_glass), stringResource(R.string.set_glass_hint), glassOn) { settings.setGlass(it) }
                    }
                    // Takes effect at the next launch.
                    SwitchRow(stringResource(R.string.set_splash), stringResource(R.string.set_splash_hint), splashOn) { settings.splashAnimation.set(it) }
                    SwitchRow(stringResource(R.string.set_bar_button_right), stringResource(R.string.set_bar_button_right_hint), barButtonRight) { settings.barButtonRight.set(it) }
        SwitchRow(stringResource(R.string.set_dim_stale), stringResource(R.string.set_dim_stale_hint), dimStale) { settings.modemDimStale.set(it) }
                }

                // Stored default for the map lines (the map's layer toggles are separate); hidden without files.
                if (keptFiles.isNotEmpty()) {
                    SettingsGroup(stringResource(R.string.nav_modem_map)) {
                        SwitchRow(stringResource(R.string.modem_on_map), null, lines) { settings.modemOnMap.set(it) }
                    }
                }
                FilesSettingsGroup(services.cellFiles, services.logSweep, onShowFile, onCollected, barRoom)

                // Qualcomm with root: DIAG over DCI (coexists with other diagnostic apps) or memory-device mode; a
                // change restarts the helper. Raw diagnostics in logs are off by default: logs grow many times larger.
                val family = qualcomm || shannon || mediatek || unisoc
                if (family || samsungWindowOffered) {
                    SettingsGroup(stringResource(R.string.nav_section_modem)) {
                        // Without root the rest of the group has little to act on.
                        if (samsungWindowOffered) {
                            com.efira.app.ui.modem.SamsungServiceModeRow(services.modem)
                        }
                        AnimatedVisibility(
                            qualcomm,
                            enter = expandVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(FAMILY_MS - 60)),
                            exit = shrinkVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(FAMILY_MS - 60)),
                        ) {
                            StackedRow(stringResource(R.string.set_diag_mode), plain(stringResource(R.string.set_diag_mode_hint))) {
                                Segmented(
                                    listOf(
                                        Segment(false, stringResource(R.string.set_diag_dci)),
                                        Segment(true, stringResource(R.string.set_diag_memory_device)),
                                    ),
                                    diagMemoryDevice,
                                    { settings.modemDiagMemoryDevice.set(it) },
                                )
                            }
                        }
                        // Qualcomm's and MediaTek's three levels (0), or Shannon's and UNISOC's on / off with its hint: keyed on
                        // the hint, so a row that fades out keeps its own text.
                        val switchHint = when {
                            qualcomm || mediatek -> 0
                            unisoc -> R.string.set_raw_diag_hint_unisoc
                            else -> R.string.set_raw_diag_hint_shannon
                        }
                        if (family) AnimatedContent(switchHint, transitionSpec = { fadeIn(tween(FAMILY_MS)) togetherWith fadeOut(tween(FAMILY_MS - 60)) }, label = "rawDiag") { hintRes ->
                            if (hintRes == 0) {
                                var askAll by rememberSaveable { mutableStateOf(false) }
                                val hint = if (mediatek) R.string.set_raw_diag_hint_mtk else R.string.set_raw_diag_hint
                                StackedRow(stringResource(R.string.set_raw_diag), plain(stringResource(hint))) {
                                    Segmented(
                                        listOf(
                                            Segment(com.efira.app.core.RawDiag.OFF, stringResource(R.string.set_raw_diag_off)),
                                            Segment(com.efira.app.core.RawDiag.STANDARD, stringResource(R.string.set_raw_diag_standard)),
                                            Segment(com.efira.app.core.RawDiag.ALL, stringResource(R.string.set_raw_diag_all)),
                                        ),
                                        rawDiag,
                                        { if (it == com.efira.app.core.RawDiag.ALL && rawDiag != it) askAll = true else settings.modemRawDiag.set(it) },
                                    )
                                    RawDiagNote(rawDiag, mediatek)
                                }
                                if (askAll) {
                                    RawDiagAllDialog(
                                        onRecord = { settings.modemRawDiag.set(com.efira.app.core.RawDiag.ALL); askAll = false },
                                        onDismiss = { askAll = false },
                                        mediatek = mediatek,
                                    )
                                }
                            } else {
                                // Shannon gives everything at the first level already, UNISOC its one log stream: on or off only.
                                SwitchRow(stringResource(R.string.set_raw_diag), stringResource(hintRes), rawDiag != com.efira.app.core.RawDiag.OFF) {
                                    settings.modemRawDiag.set(if (it) com.efira.app.core.RawDiag.STANDARD else com.efira.app.core.RawDiag.OFF)
                                }
                            }
                        }
                        if (shannon && menuPortOffered) {
                            SwitchRow(stringResource(R.string.set_menu_over_port), stringResource(R.string.set_menu_over_port_hint), menuOverPort) { settings.shannonMenuOverPort.set(it) }
                        }
                    }
                }

                com.efira.app.ui.modem.CarSettingsGroup(settings)

                SettingsGroup(stringResource(R.string.set_group_battery)) {
                    SwitchRow(stringResource(R.string.set_location_always), stringResource(R.string.set_location_always_hint), locationAlways) { settings.locationAlways.set(it) }
                    SwitchRow(stringResource(R.string.set_keep_screen), stringResource(R.string.set_keep_screen_hint), keepScreenOn) { settings.keepScreenOn.set(it) }
                }

                SettingsGroup(stringResource(R.string.set_group_privacy)) {
                    SwitchRow(stringResource(R.string.set_hide_ids), stringResource(R.string.set_hide_ids_hint), HiddenIds.on, onChange = HiddenIds::set)
                    if (ScreenshotCover.supported) {
                        SwitchRow(stringResource(R.string.set_hide_ids_shots), stringResource(R.string.set_hide_ids_shots_hint), HiddenIds.inScreenshots, onChange = HiddenIds::setInScreenshots)
                    }
                }

                // The caption setting is the same one the screenshot preview toggles.
                SettingsGroup(stringResource(R.string.set_group_screenshots)) {
                    SwitchRow(stringResource(R.string.set_shot_button), stringResource(R.string.set_shot_button_hint), shotButton) { settings.screenshotButton.set(it) }
                    // The rest shapes only the button's shots.
                    ShotButtonRows(shotButton) {
                        SwitchRow(stringResource(R.string.set_shot_full_page), stringResource(R.string.set_shot_full_page_hint), shotFullPage) { settings.screenshotFullPage.set(it) }
                        InsetLine()
                        SwitchRow(stringResource(R.string.set_shot_trim), stringResource(R.string.set_shot_trim_hint), shotTrim) { settings.screenshotTrim.set(it) }
                        InsetLine()
                        SwitchRow(stringResource(R.string.set_shot_caption), stringResource(R.string.set_shot_caption_hint), shotCaption) { settings.screenshotCaption.set(it) }
                        InsetLine()
                        ShotPopupRows(settings)
                    }
                }

                BackupGroup(services)

                // Hidden in builds without updates (a debug build not made for the debug channel).
                if (services.updater.enabled) {
                    SettingsGroup(stringResource(R.string.update_title)) { UpdateRows(services.updater, settings) }
                }

                Column {
                    SettingsFooter(services, barRoom)
                    Spacer(Modifier.height(barRoom))
                }
            }
        }
    }
}

/** Rows that change with the modem family, on its one change at run time (UNISOC ruled out). */
private const val FAMILY_MS = 220
