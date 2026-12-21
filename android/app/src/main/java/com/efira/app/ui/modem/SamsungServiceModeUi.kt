package com.efira.app.ui.modem

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.shizuku.ServiceModeReading
import com.efira.app.modem.shizuku.ServiceModeWindow
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.CardRows
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.StackedRow
import com.efira.app.ui.settings.plain
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay

/**
 * Settings row and control sheet for Samsung's `*#0011#` background virtual window without root (through Shizuku).
 * Call only on Android 10+ Samsung devices when root reading is not active.
 */
@Composable
internal fun SamsungServiceModeRow(modem: ModemMonitor) {
    val colors = appColors
    val context = LocalContext.current
    val state by modem.samsungWindow.state.collectAsStateWithLifecycle()
    // The reader also works without the window (the menu on screen or in a pop-up): polled at its refresh rate.
    val reading by produceState(ServiceModeReading.NONE, modem) {
        while (true) {
            value = modem.samsungWindow.reading()
            delay(1_000L)
        }
    }
    var open by rememberSaveable { mutableStateOf(false) }

    SettingsRow(
        stringResource(R.string.shizuku_samsung_sm_title),
        plain(stringResource(R.string.shizuku_samsung_sm_hint)),
        onClick = { open = true },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusPill(state, reading)
                AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 15.dp)
            }
        },
    )

    GlassModalSheet(open, { open = false }, cornerRadius = 14.dp) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.shizuku_samsung_sm_title), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground)
                Text(stringResource(R.string.shizuku_samsung_sm_subtitle), style = AppType.xs, color = colors.mutedForeground)
            }
            StatusPill(state, reading)
        }
        Hairline(colors.border)
        Column(
            Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(12.dp)
                .animateContentSize(tween(ANIM_MS)),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CardRows {
                StackedRow(stringResource(R.string.shizuku_samsung_sm_sim), plain(stringResource(R.string.shizuku_samsung_sm_sim_hint))) {
                    Segmented(
                        listOf(
                            Segment(1, stringResource(R.string.shizuku_samsung_sm_sim_n, 1), R.drawable.ic_sim),
                            Segment(2, stringResource(R.string.shizuku_samsung_sm_sim_n, 2), R.drawable.ic_sim),
                        ),
                        state.sim,
                        modem.samsungWindow::selectSim,
                    )
                }
            }

            val showGuide = state.phase == ServiceModeWindow.Phase.OFF ||
                state.phase == ServiceModeWindow.Phase.SETUP_REQUIRED ||
                state.phase == ServiceModeWindow.Phase.ERROR
            AnimatedVisibility(
                showGuide,
                enter = expandVertically(tween(ANIM_MS)) + fadeIn(tween(ANIM_MS)),
                exit = shrinkVertically(tween(ANIM_MS)) + fadeOut(tween(ANIM_MS)),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        stringResource(R.string.shizuku_samsung_sm_guide),
                        style = AppType.xs,
                        color = colors.mutedForeground,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    SetButton(
                        stringResource(R.string.shizuku_samsung_sm_dial),
                        {
                            runCatching {
                                val dial = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode("*#0011#")))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(dial)
                            }
                        },
                        Modifier.fillMaxWidth(),
                        kind = BtnKind.OUTLINE,
                        icon = R.drawable.ic_phone,
                    )
                }
            }

            val detail = whyText(state).takeIf { !onScreen(state, reading) }
            var keptDetail by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
            if (detail != null) keptDetail = detail to (state.phase == ServiceModeWindow.Phase.ERROR)
            AnimatedVisibility(
                detail != null,
                enter = expandVertically(tween(ANIM_MS)) + fadeIn(tween(ANIM_MS)),
                exit = shrinkVertically(tween(ANIM_MS)) + fadeOut(tween(ANIM_MS)),
            ) {
                keptDetail?.let { kept ->
                    AnimatedContent(
                        kept,
                        transitionSpec = { fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS)) },
                        label = "sm-detail",
                    ) { (text, failed) ->
                        Text(
                            text,
                            style = AppType.xs,
                            color = if (failed) colors.destructive else colors.amber,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                }
            }

            // Keyed on the action, not the phase: phases that share an action must not re-run the transition.
            val action = when (state.phase) {
                ServiceModeWindow.Phase.STARTING -> SmAction.STARTING
                ServiceModeWindow.Phase.READING, ServiceModeWindow.Phase.NO_READINGS, ServiceModeWindow.Phase.WAITING_UNLOCK -> SmAction.STOP
                else -> SmAction.START
            }
            AnimatedContent(
                action,
                transitionSpec = { fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS)) },
                label = "sm-action",
            ) { shown ->
                when (shown) {
                    SmAction.STARTING -> SetButton(
                        stringResource(R.string.shizuku_samsung_sm_starting),
                        {},
                        Modifier.fillMaxWidth(),
                        kind = BtnKind.PRIMARY,
                        loading = true,
                    )
                    SmAction.STOP -> SetButton(
                        stringResource(R.string.shizuku_samsung_sm_stop),
                        modem.samsungWindow::stop,
                        Modifier.fillMaxWidth(),
                        kind = BtnKind.OUTLINE,
                        icon = R.drawable.ic_stop_circle,
                    )
                    SmAction.START -> SetButton(
                        stringResource(R.string.shizuku_samsung_sm_start),
                        modem.samsungWindow::start,
                        Modifier.fillMaxWidth(),
                        kind = BtnKind.PRIMARY,
                        icon = R.drawable.ic_play,
                    )
                }
            }
        }
    }
}

private enum class SmAction { STARTING, STOP, START }

/** The reader gets figures from the menu on the phone's screen while no window of ours runs. */
private fun onScreen(state: ServiceModeWindow.State, reading: ServiceModeReading): Boolean =
    reading.fresh && reading.merged && (state.phase == ServiceModeWindow.Phase.OFF || state.phase == ServiceModeWindow.Phase.SETUP_REQUIRED || state.phase == ServiceModeWindow.Phase.ERROR)

/** What to tell the user about the state: why no readings, or what setup is needed; null when nothing. */
@Composable
private fun whyText(state: ServiceModeWindow.State): String? {
    val shown = state.phase == ServiceModeWindow.Phase.NO_READINGS ||
        state.phase == ServiceModeWindow.Phase.SETUP_REQUIRED ||
        state.phase == ServiceModeWindow.Phase.ERROR
    if (!shown) return null
    return when (state.reason) {
        ServiceModeWindow.Reason.SILENT -> stringResource(R.string.shizuku_samsung_sm_why_silent)
        ServiceModeWindow.Reason.MENU -> stringResource(R.string.shizuku_samsung_sm_why_menu, state.sim)
        ServiceModeWindow.Reason.NO_SIM_ROW -> stringResource(R.string.shizuku_samsung_sm_why_no_row, state.sim)
        ServiceModeWindow.Reason.DUMP_FAILED -> stringResource(R.string.shizuku_samsung_sm_why_dump)
        ServiceModeWindow.Reason.UNREAD -> stringResource(R.string.shizuku_samsung_sm_why_unread)
        ServiceModeWindow.Reason.OTHER_SIM -> stringResource(R.string.shizuku_samsung_sm_why_other_sim)
        ServiceModeWindow.Reason.NO_MATCH -> stringResource(R.string.shizuku_samsung_sm_why_no_match, state.sim)
        ServiceModeWindow.Reason.CLOSED -> stringResource(R.string.shizuku_samsung_sm_why_closed)
        ServiceModeWindow.Reason.NOT_IN_RECENTS -> stringResource(R.string.shizuku_samsung_sm_why_recents)
        ServiceModeWindow.Reason.OTHER, null -> state.detail
    }
}

@Composable
private fun StatusPill(state: ServiceModeWindow.State, reading: ServiceModeReading) {
    val colors = appColors
    val screen = onScreen(state, reading)
    val targetInk = when {
        screen -> colors.emerald
        else -> when (state.phase) {
            ServiceModeWindow.Phase.READING -> colors.emerald
            ServiceModeWindow.Phase.NO_READINGS, ServiceModeWindow.Phase.WAITING_UNLOCK, ServiceModeWindow.Phase.SETUP_REQUIRED -> colors.amber
            ServiceModeWindow.Phase.ERROR -> colors.destructive
            ServiceModeWindow.Phase.OFF, ServiceModeWindow.Phase.STARTING -> colors.mutedForeground
        }
    }
    val targetFill = when {
        screen -> colors.emerald.copy(alpha = 0.14f)
        else -> when (state.phase) {
            ServiceModeWindow.Phase.READING -> colors.emerald.copy(alpha = 0.14f)
            ServiceModeWindow.Phase.NO_READINGS, ServiceModeWindow.Phase.WAITING_UNLOCK, ServiceModeWindow.Phase.SETUP_REQUIRED -> colors.amber.copy(alpha = 0.14f)
            ServiceModeWindow.Phase.ERROR -> colors.destructive.copy(alpha = 0.14f)
            ServiceModeWindow.Phase.OFF, ServiceModeWindow.Phase.STARTING -> colors.muted
        }
    }
    val ink by animateColorAsState(targetInk, tween(ANIM_MS), label = "sm-ink")
    val fill by animateColorAsState(targetFill, tween(ANIM_MS), label = "sm-fill")
    val label = when {
        screen -> reading.slot?.let { stringResource(R.string.shizuku_samsung_sm_on_screen, it + 1) }
            ?: stringResource(R.string.shizuku_samsung_sm_on_screen_any)
        else -> when (state.phase) {
            ServiceModeWindow.Phase.OFF -> stringResource(R.string.shizuku_samsung_sm_off)
            ServiceModeWindow.Phase.STARTING -> stringResource(R.string.shizuku_samsung_sm_starting)
            ServiceModeWindow.Phase.READING -> stringResource(R.string.shizuku_samsung_sm_active, state.sim)
            ServiceModeWindow.Phase.NO_READINGS -> stringResource(R.string.shizuku_samsung_sm_no_readings)
            ServiceModeWindow.Phase.WAITING_UNLOCK -> stringResource(R.string.shizuku_samsung_sm_waiting)
            ServiceModeWindow.Phase.SETUP_REQUIRED -> stringResource(R.string.shizuku_samsung_sm_setup)
            ServiceModeWindow.Phase.ERROR -> stringResource(R.string.shizuku_samsung_sm_error)
        }
    }
    Box(
        Modifier
            .background(fill, CircleShape)
            .padding(horizontal = 9.dp, vertical = 3.dp)
            .animateContentSize(tween(ANIM_MS)),
    ) {
        AnimatedContent(
            label,
            transitionSpec = { fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS)) },
            label = "sm-status",
        ) { text ->
            Text(text, style = AppType.xsMedium, color = ink, maxLines = 1)
        }
    }
}

private const val ANIM_MS = 220
