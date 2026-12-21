package com.efira.app.ui.modem

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.core.Settings
import com.efira.app.modem.CrashLog

enum class ModemSection { MODEM, MAP, FORCING, INFO }

/**
 * Section state shared by the modem page and the floating bar. The page sets [forcing] when forcing is available (root)
 * and [forced] while anything is forced.
 */
@Stable
class ModemNav(section: ModemSection = ModemSection.MODEM) {
    var section by mutableStateOf(section)
    var forcing by mutableStateOf(false)
    var forced by mutableStateOf(false)

    /** True when the host screen offers a map under the modem. */
    var map by mutableStateOf(false)

    /** The map without its panels, buttons and the floating bar; toggled by a tap off the track. */
    var mapBare by mutableStateOf(false)

    /** The modem page leaves a column at the right to the map, which the host shows there in the modem section. */
    var mapBeside by mutableStateOf(false)

    /** Where the floating bar ends, px from the window's left; set by the bar. 0: no bar. */
    var barEnd by androidx.compose.runtime.mutableIntStateOf(0)

    companion object {
        val Saver: Saver<ModemNav, String> = Saver(save = { it.section.name }, restore = { name -> ModemNav(ModemSection.valueOf(name)) })
    }
}

@Composable
fun rememberModemNav(): ModemNav {
    val nav = rememberSaveable(saver = ModemNav.Saver) { ModemNav() }
    DisposableEffect(nav) {
        val told = { nav.section.name }
        CrashLog.section = told
        onDispose { if (CrashLog.section === told) CrashLog.section = null }
    }
    return nav
}

/**
 * True when the floating bar is hidden: by Settings.modemBarHidden on the modem pages, or on a bare map
 * ([ModemNav.mapBare]). Forcing and Info always keep it.
 */
@Composable
fun ModemNav.barAway(settings: Settings): Boolean {
    val hidden by settings.modemBarHidden.state.collectAsStateWithLifecycle()
    return hidden && section == ModemSection.MODEM || mapBare && section == ModemSection.MAP
}

/**
 * Toggles the floating bar on an otherwise unused tap. Components that consume taps without acting on them
 * (long-press-only rows, a chart's double tap) call it.
 */
internal val LocalPageTap = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Detects a tap nothing else consumed: one pointer, within touch slop, released before the long-press timeout. Consumes
 * nothing itself.
 */
internal fun Modifier.emptyTap(onTap: () -> Unit): Modifier = pointerInput(onTap) {
    awaitEachGesture {
        val down = awaitFirstDown()
        // The gesture scope's own timeout; a plain coroutine one is not allowed here.
        val tapped = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            var result: Boolean? = null
            while (result == null) {
                val change = awaitPointerEvent().changes.singleOrNull()
                result = when {
                    change == null || change.id != down.id || change.isConsumed -> false
                    change.changedToUp() -> true
                    (change.position - down.position).getDistance() > viewConfiguration.touchSlop -> false
                    else -> null
                }
            }
            result
        }
        if (tapped == true) onTap()
    }
}
