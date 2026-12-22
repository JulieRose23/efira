package com.efira.app.ui.modem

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.shizuku.ServiceModeReading
import com.efira.app.modem.shizuku.ServiceModeWindow
import com.efira.app.modem.shizuku.ServiceModeWindow.Phase
import com.efira.app.modem.shizuku.ServiceModeWindow.Reason
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.Card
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
    val state by modem.samsungWindow.state.collectAsStateWithLifecycle()
    val screen = fromTheScreen(modem, state)
    var open by rememberSaveable { mutableStateOf(false) }

    SettingsRow(
        stringResource(R.string.shizuku_samsung_sm_title),
        plain(stringResource(R.string.shizuku_samsung_sm_hint)),
        onClick = { open = true },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // One short word: a longer one would leave the text beside it a narrow column.
                StatusPill(state, screen, short = true)
                AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 15.dp)
            }
        },
    )
    ServiceModeSheet(modem, open) { open = false }
}

/** The reader gets figures from the menu on the phone's screen while no window of ours runs: polled at its refresh rate. */
@Composable
private fun fromTheScreen(modem: ModemMonitor, state: ServiceModeWindow.State): ServiceModeReading? {
    val reading by produceState(ServiceModeReading.NONE, modem) {
        while (true) {
            value = modem.samsungWindow.reading()
            delay(1_000L)
        }
    }
    return reading.takeIf { it.fresh && it.merged && (state.phase == Phase.OFF || state.phase == Phase.SETUP_REQUIRED || state.phase == Phase.ERROR) }
}

@Composable
private fun ServiceModeSheet(modem: ModemMonitor, open: Boolean, onDismiss: () -> Unit) {
    val colors = appColors
    val window = modem.samsungWindow
    val state by window.state.collectAsStateWithLifecycle()
    val screen = fromTheScreen(modem, state)
    GlassModalSheet(open, onDismiss, cornerRadius = 14.dp) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.shizuku_samsung_sm_title), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground)
                Text(stringResource(R.string.shizuku_samsung_sm_subtitle), style = AppType.xs, color = colors.mutedForeground)
            }
            StatusPill(state, screen, short = false)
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
                    val chosen by modem.serviceModeSim.collectAsStateWithLifecycle()
                    Segmented(
                        listOf(
                            Segment(ServiceModeWindow.AUTO, stringResource(R.string.shizuku_samsung_sm_sim_auto), R.drawable.ic_sim_dual),
                            Segment(1, stringResource(R.string.shizuku_samsung_sm_sim_n, 1), R.drawable.ic_sim),
                            Segment(2, stringResource(R.string.shizuku_samsung_sm_sim_n, 2), R.drawable.ic_sim),
                        ),
                        chosen,
                        window::selectSim,
                    )
                }
            }
            // The text stays for the moment an opening takes, so the height does.
            val words = words(state).takeUnless { state.phase == Phase.STARTING }
            Fading(words ?: Words(stringResource(R.string.shizuku_samsung_sm_about), null)) { shown ->
                Text(shown.text, style = AppType.xs, color = shown.ink ?: colors.mutedForeground, modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp))
            }
            StartButton(window, state)
            AnimatedVisibility(
                state.on,
                enter = expandVertically(tween(ANIM_MS)) + fadeIn(tween(ANIM_MS)),
                exit = shrinkVertically(tween(ANIM_MS)) + fadeOut(tween(ANIM_MS)),
            ) {
                SetButton(
                    stringResource(R.string.shizuku_samsung_sm_turn_off), window::turnOff, Modifier.fillMaxWidth(),
                    kind = BtnKind.OUTLINE, icon = R.drawable.ic_stop_circle,
                )
            }
        }
    }
}

/**
 * The one step left for the user, if there is one: switch on, open the menu's code, try again. It turns while the start
 * it was pressed for goes on; one the app makes by itself brings no button.
 */
@Composable
private fun StartButton(window: ServiceModeWindow, state: ServiceModeWindow.State) {
    var pressed by remember { mutableStateOf(false) }
    LaunchedEffect(state.phase) { if (state.phase != Phase.STARTING && state.phase != Phase.OFF) pressed = false }
    val step = when (state.phase) {
        Phase.OFF -> if (state.on) Step.AGAIN else Step.TURN_ON
        Phase.STARTING -> Step.STARTING.takeIf { pressed }
        Phase.DIALING -> Step.OPEN
        Phase.SETUP_REQUIRED -> if (state.reason == Reason.NOT_IN_RECENTS) Step.OPEN else Step.AGAIN
        Phase.ERROR, Phase.NO_READINGS -> Step.AGAIN
        Phase.READING, Phase.WAITING_UNLOCK -> null
    }
    var kept by remember { mutableStateOf(Step.TURN_ON) }
    if (step != null) kept = step
    AnimatedVisibility(
        step != null,
        enter = expandVertically(tween(ANIM_MS)) + fadeIn(tween(ANIM_MS)),
        exit = shrinkVertically(tween(ANIM_MS)) + fadeOut(tween(ANIM_MS)),
    ) {
        Fading(kept) { shown ->
            SetButton(
                stringResource(
                    when (shown) {
                        Step.TURN_ON -> R.string.shizuku_samsung_sm_turn_on
                        Step.STARTING -> R.string.shizuku_samsung_sm_starting
                        Step.OPEN -> R.string.shizuku_samsung_sm_open
                        Step.AGAIN -> R.string.shizuku_samsung_sm_again
                    },
                ),
                {
                    if (shown != Step.STARTING) {
                        pressed = true
                        window.turnOn()
                    }
                },
                Modifier.fillMaxWidth(),
                kind = BtnKind.PRIMARY,
                icon = when (shown) {
                    Step.TURN_ON -> R.drawable.ic_play
                    Step.STARTING -> null
                    Step.OPEN -> R.drawable.ic_phone
                    Step.AGAIN -> R.drawable.ic_refresh
                },
                loading = shown == Step.STARTING,
            )
        }
    }
}

private enum class Step { TURN_ON, STARTING, OPEN, AGAIN }

/** A line about the state; [ink] null for the quiet colour. */
private data class Words(val text: String, val ink: Color?)

/** What the state means for the user, and what is left to do; null while it reads or is off. */
@Composable
private fun words(state: ServiceModeWindow.State): Words? {
    val colors = appColors
    val text = when (state.phase) {
        Phase.READING -> return null
        Phase.OFF -> return if (state.on) Words(stringResource(R.string.shizuku_samsung_sm_waiting_shizuku), null) else null
        Phase.STARTING -> return Words(stringResource(R.string.shizuku_samsung_sm_opening), null)
        Phase.WAITING_UNLOCK -> return Words(stringResource(R.string.shizuku_samsung_sm_locked), null)
        Phase.DIALING -> stringResource(R.string.shizuku_samsung_sm_dialing)
        Phase.NO_READINGS, Phase.SETUP_REQUIRED, Phase.ERROR -> when (state.reason) {
            Reason.SILENT -> stringResource(R.string.shizuku_samsung_sm_why_silent)
            Reason.MENU -> stringResource(R.string.shizuku_samsung_sm_why_menu, state.sim)
            Reason.NO_SIM_ROW -> stringResource(R.string.shizuku_samsung_sm_why_no_row, state.sim)
            Reason.DUMP_FAILED -> stringResource(R.string.shizuku_samsung_sm_why_dump)
            Reason.UNREAD -> stringResource(R.string.shizuku_samsung_sm_why_unread)
            Reason.OTHER_SIM -> stringResource(R.string.shizuku_samsung_sm_why_other_sim)
            Reason.NO_MATCH -> stringResource(R.string.shizuku_samsung_sm_why_no_match, state.sim)
            Reason.CLOSED -> stringResource(R.string.shizuku_samsung_sm_why_closed)
            Reason.NOT_IN_RECENTS -> stringResource(R.string.shizuku_samsung_sm_why_recents)
            Reason.NO_SHIZUKU -> stringResource(R.string.shizuku_samsung_sm_why_shizuku)
            Reason.OTHER, null -> state.detail ?: return null
        }
    }
    return Words(text, if (state.phase == Phase.ERROR) colors.destructive else colors.amber)
}

/**
 * In place of a page's figures while the service mode is on but has none for the SIM: what it is doing, or the step left
 * for the user.
 */
@Composable
internal fun ServiceModeWait(modem: ModemMonitor, slot: Int) {
    val state by modem.samsungWindow.state.collectAsStateWithLifecycle()
    // Still on the other SIM's page: about to be opened on this one's.
    val turning = state.phase == Phase.READING && state.sim != slot + 1
    Card {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp).animateContentSize(tween(ANIM_MS)), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Fading(words(if (turning) state.copy(phase = Phase.STARTING) else state) ?: Words(stringResource(R.string.shizuku_samsung_sm_waiting_data), null)) { shown ->
                Text(shown.text, style = AppType.sm, color = shown.ink ?: appColors.mutedForeground, modifier = Modifier.fillMaxWidth())
            }
            // While it opens there is nothing to press.
            if (state.phase != Phase.OFF && state.phase != Phase.STARTING) StartButton(modem.samsungWindow, state)
        }
    }
}

/** On a Samsung read without root: what the service mode adds, with the switch. */
@Composable
internal fun ServiceModeOffer(modem: ModemMonitor) {
    val state by modem.samsungWindow.state.collectAsStateWithLifecycle()
    AnimatedVisibility(
        !state.on,
        enter = expandVertically(tween(ANIM_MS)) + fadeIn(tween(ANIM_MS)),
        exit = shrinkVertically(tween(ANIM_MS)) + fadeOut(tween(ANIM_MS)),
    ) {
        Column(Modifier.padding(top = 10.dp)) {
            Card {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column {
                        Text(stringResource(R.string.shizuku_samsung_sm_offer), style = AppType.sm.copy(fontWeight = FontWeight(500)), color = appColors.foreground)
                        Text(stringResource(R.string.shizuku_samsung_sm_offer_text), style = AppType.xs, color = appColors.mutedForeground)
                    }
                    SetButton(stringResource(R.string.shizuku_samsung_sm_turn_on), modem.samsungWindow::turnOn, Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_play)
                }
            }
        }
    }
}

@Composable
private fun <T> Fading(value: T, content: @Composable (T) -> Unit) = AnimatedContent(
    value, transitionSpec = { fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS)) }, label = "sm-fading",
) { content(it) }

@Composable
private fun StatusPill(state: ServiceModeWindow.State, screen: ServiceModeReading?, short: Boolean) {
    val colors = appColors
    val targetInk = when {
        screen != null -> colors.emerald
        else -> when (state.phase) {
            Phase.READING -> colors.emerald
            Phase.NO_READINGS, Phase.DIALING, Phase.SETUP_REQUIRED -> colors.amber
            Phase.ERROR -> colors.destructive
            Phase.OFF, Phase.STARTING, Phase.WAITING_UNLOCK -> colors.mutedForeground
        }
    }
    val quiet = targetInk == colors.mutedForeground
    val ink by animateColorAsState(targetInk, tween(ANIM_MS), label = "sm-ink")
    val fill by animateColorAsState(if (quiet) colors.muted else targetInk.copy(alpha = 0.14f), tween(ANIM_MS), label = "sm-fill")
    val sim = if (screen != null) screen.slot?.plus(1) else state.sim
    val label = when {
        screen != null || state.phase == Phase.READING ->
            if (short || sim == null) stringResource(R.string.shizuku_samsung_sm_reading) else stringResource(R.string.shizuku_samsung_sm_active, sim)
        else -> stringResource(
            when (state.phase) {
                Phase.OFF -> if (state.on) R.string.shizuku_samsung_sm_paused else R.string.shizuku_samsung_sm_off
                Phase.STARTING -> R.string.shizuku_samsung_sm_starting
                Phase.DIALING, Phase.SETUP_REQUIRED -> R.string.shizuku_samsung_sm_setup
                Phase.NO_READINGS -> R.string.shizuku_samsung_sm_no_readings
                Phase.WAITING_UNLOCK -> R.string.shizuku_samsung_sm_waiting
                Phase.ERROR, Phase.READING -> R.string.shizuku_samsung_sm_error
            },
        )
    }
    Box(
        Modifier
            .background(fill, CircleShape)
            .padding(horizontal = 9.dp, vertical = 3.dp)
            .animateContentSize(tween(ANIM_MS)),
    ) {
        Fading(label) { text -> Text(text, style = AppType.xsMedium, color = ink, maxLines = 1, softWrap = false) }
    }
}

private const val ANIM_MS = 220
