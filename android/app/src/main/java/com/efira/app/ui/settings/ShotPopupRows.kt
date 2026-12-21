package com.efira.app.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.Settings
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.theme.appColors

/**
 * Pop-up bars the app's own screenshots leave out (ui/shot/ShotPopups.kt): a row that opens a switch for each. The
 * row's hint names those left out.
 */
@Composable
internal fun ShotPopupRows(settings: Settings) {
    val colors = appColors
    val replay by settings.screenshotHideReplay.state.collectAsStateWithLifecycle()
    val speed by settings.screenshotHideSpeedTest.state.collectAsStateWithLifecycle()
    val script by settings.screenshotHideScript.state.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 0f else 180f, tween(OPEN_MS, easing = FastOutSlowInEasing), label = "shot-popups-turn")
    val replayName = stringResource(R.string.set_shot_popup_replay)
    val speedName = stringResource(R.string.set_shot_popup_speed)
    val scriptName = stringResource(R.string.set_shot_popup_script)
    val left = listOfNotNull(replayName.takeIf { replay }, speedName.takeIf { speed }, scriptName.takeIf { script })
    val summary = if (left.isEmpty()) stringResource(R.string.set_shot_popups_none) else left.joinToString(", ")
    Column {
        SettingsRow(
            stringResource(R.string.set_shot_popups),
            plain(summary),
            onClick = { open = !open },
            trailing = { AppIcon(R.drawable.ic_chevron_up, Modifier.graphicsLayer { rotationZ = turn }, tint = colors.mutedForeground, size = 14.dp) },
        )
        AnimatedVisibility(
            open,
            enter = expandVertically(tween(OPEN_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(OPEN_MS - 60)),
            exit = shrinkVertically(tween(CLOSE_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(CLOSE_MS - 60)),
        ) {
            Column {
                InsetLine()
                SwitchRow(replayName, stringResource(R.string.set_shot_popup_replay_hint), replay) { settings.screenshotHideReplay.set(it) }
                InsetLine()
                SwitchRow(speedName, stringResource(R.string.set_shot_popup_speed_hint), speed) { settings.screenshotHideSpeedTest.set(it) }
                InsetLine()
                SwitchRow(scriptName, stringResource(R.string.set_shot_popup_script_hint), script) { settings.screenshotHideScript.set(it) }
                CardNote(stringResource(R.string.set_shot_popups_note))
            }
        }
    }
}

/** Rows that matter only while the screenshot button is [shown]: one card child, folded away with it. */
@Composable
internal fun ShotButtonRows(shown: Boolean, rows: @Composable () -> Unit) {
    AnimatedVisibility(
        shown,
        enter = expandVertically(tween(OPEN_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(OPEN_MS - 60)),
        exit = shrinkVertically(tween(CLOSE_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(CLOSE_MS - 60)),
    ) {
        Column { rows() }
    }
}

/** A hairline between rows inside one card child, inset as CardRows' own. */
@Composable
internal fun InsetLine() {
    Box(Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(1.dp).background(appColors.border))
}

private const val OPEN_MS = 240
private const val CLOSE_MS = 200
