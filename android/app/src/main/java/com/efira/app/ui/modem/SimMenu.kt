package com.efira.app.ui.modem

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.SimControl
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.coversWhole
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** The phone's SIMs, re-read when Android reports a change and after our own changes. */
@Stable
internal class PhoneSims(val control: SimControl) {
    var list by mutableStateOf(emptyList<SimControl.PhoneSim>())
        private set

    /** Whether this phone can turn off a physical SIM; null until asked. */
    var physicalOff by mutableStateOf<Boolean?>(null)
        private set

    /** Asked once, when a menu with a working route first opens. */
    suspend fun refreshCaps() {
        if (physicalOff == null) physicalOff = control.canTurnOffPhysical()
    }

    /** eSIM profiles as last read; an eSIM's menu re-reads them on open. */
    var esims by mutableStateOf(emptyList<SimControl.Esim>())
        private set

    suspend fun refresh() {
        list = withContext(Dispatchers.IO) { runCatching { control.read() }.getOrDefault(emptyList()) }
    }

    suspend fun refreshEsims() {
        runCatching { control.esims() }.onSuccess { esims = it }
    }

    /** Profiles on [slot]'s eUICC, active and inactive, in card order; empty for a physical SIM. */
    fun esimsOf(slot: Int): List<SimControl.Esim> {
        val on = esims.firstOrNull { it.slot == slot } ?: return emptyList()
        return esims.filter { it.cardId == on.cardId && (it.slot < 0 || it.slot == slot) }
    }
}

/** Lets the SIM switch read the phone's SIMs (turned-off ones included) and open a SIM's menu. */
internal class SimMenuHost(val phone: PhoneSims, val open: (slot: Int, bounds: Rect) -> Unit)

internal val LocalSimMenu = staticCompositionLocalOf<SimMenuHost?> { null }

/** An open SIM menu: the slot, the switch's bounds on screen, and the route for changes. */
internal class SimMenu(val slot: Int, val bounds: Rect, val route: SimControl.Route)

/** A SIM's menu. Without a route (no root or Shizuku) it offers only Android's own SIM settings. */
@Composable
internal fun SimMenuOverlay(
    menu: SimMenu,
    origin: Offset,
    sim: SimControl.PhoneSim?,
    network: String,
    /** eSIM profiles of the SIM's card; empty for a physical SIM or while loading. */
    esims: List<SimControl.Esim>,
    /** False for a physical SIM on a radio that cannot turn it off. */
    canTurnOff: Boolean,
    onData: () -> Unit,
    onReregister: () -> Unit,
    onEsim: (SimControl.Esim) -> Unit,
    onEnabled: (Boolean) -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit,
    /** False while fading out; [onGone] is called once it is gone. */
    visible: Boolean = true,
    onGone: () -> Unit = {},
) {
    val colors = appColors
    BackHandler(visible, onBack = onDismiss)
    // While fading out, taps pass through to the page.
    if (visible) Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss))
    val shown = remember { MutableTransitionState(false) }
    shown.targetState = visible
    LaunchedEffect(shown.isIdle, shown.currentState, visible) {
        if (!visible && shown.isIdle && !shown.currentState) onGone()
    }
    Layout(
        content = {
            AnimatedVisibility(
                shown,
                enter = fadeIn(tween(100)) + scaleIn(tween(100), initialScale = 0.95f, transformOrigin = TransformOrigin(1f, 0f)),
                exit = fadeOut(tween(100)) + scaleOut(tween(100), targetScale = 0.95f, transformOrigin = TransformOrigin(1f, 0f)),
            ) {
                GlassBox(colors.glassSheet, RoundedCornerShape(10.dp), coversWhole(), shadow = 8.dp) {
                    // Min width on the column, not just the glass, so rows fill the menu. Rows loaded after opening
                    // unfold, and a longer name widens the menu gradually ([easedWidth]).
                    Column(Modifier.widthIn(min = 200.dp, max = 300.dp).padding(4.dp).then(easedWidth())) {
                        Text(
                            listOf("SIM ${menu.slot + 1}", network).filter { it.isNotEmpty() }.joinToString(" · "),
                            style = AppType.xs, color = colors.mutedForeground, maxLines = 1,
                            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
                        )
                        when {
                            sim == null || menu.route == SimControl.Route.NONE ->
                                Item(R.drawable.ic_settings, stringResource(R.string.modem_sim_settings), onClick = onSettings)
                            sim.enabled -> {
                                Item(R.drawable.ic_cellular, stringResource(R.string.modem_sim_data), checked = sim.data && sim.dataOn, onClick = onData)
                                Item(R.drawable.ic_refresh, stringResource(R.string.modem_sim_reregister), onClick = onReregister)
                                // Keeps the last multi-profile list so the rows fade out unchanged.
                                val profiles = remember { mutableStateOf(esims) }
                                if (esims.size > 1) profiles.value = esims
                                AnimatedVisibility(esims.size > 1, enter = UNFOLD, exit = FOLD) {
                                    Column {
                                        Line()
                                        Text("eSIM", style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 2.dp, bottom = 2.dp))
                                        for (profile in profiles.value) {
                                            Item(R.drawable.ic_sim, profile.name.ifEmpty { "#${profile.subId}" }, checked = profile.slot == menu.slot) {
                                                if (profile.slot != menu.slot) onEsim(profile)
                                            }
                                        }
                                    }
                                }
                                AnimatedVisibility(canTurnOff, enter = UNFOLD, exit = FOLD) {
                                    Column {
                                        Line()
                                        Item(R.drawable.ic_power_off, stringResource(R.string.modem_sim_turn_off), tint = colors.destructive) { onEnabled(false) }
                                    }
                                }
                            }
                            else -> Item(R.drawable.ic_sim, stringResource(R.string.modem_sim_turn_on)) { onEnabled(true) }
                        }
                    }
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { measurables, constraints ->
        // No child after fading out, until onGone removes the overlay.
        val placeable = measurables.firstOrNull()?.measure(constraints.copy(minWidth = 0, minHeight = 0))
            ?: return@Layout layout(constraints.maxWidth, constraints.maxHeight) {}
        val margin = 12.dp.roundToPx()
        // Below the switch, right-aligned with it.
        val y = (menu.bounds.bottom - origin.y).toInt() + 4.dp.roundToPx()
        val x = ((menu.bounds.right - origin.x).toInt() - placeable.width).coerceIn(margin, (constraints.maxWidth - placeable.width - margin).coerceAtLeast(margin))
        layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(x, y) }
    }
}

/** Growth for rows loaded after the menu opened; [UNFOLD] fades them in slightly behind. */
private val MENU_GROWTH = spring(dampingRatio = 1f, stiffness = 400f, visibilityThreshold = 1f)
private val UNFOLD = expandVertically(spring(dampingRatio = 1f, stiffness = 400f, visibilityThreshold = IntSize.VisibilityThreshold)) +
    fadeIn(tween(220, delayMillis = 60))
private val FOLD = shrinkVertically(tween(160)) + fadeOut(tween(120))

/**
 * Like IntrinsicSize.Max, but eases to a new width instead of jumping. Content is laid out at each width on the way, so
 * nothing inside jumps either.
 */
@Composable
private fun easedWidth(): Modifier {
    val scope = rememberCoroutineScope()
    val width = remember { Animatable(-1f) }
    // Target width, kept outside the snapshot: written during measure.
    val aim = remember { floatArrayOf(-1f) }
    return Modifier.layout { measurable, constraints ->
        val target = measurable.maxIntrinsicWidth(constraints.maxHeight).coerceIn(constraints.minWidth, constraints.maxWidth)
        val first = aim[0] < 0f
        if (aim[0] != target.toFloat()) {
            aim[0] = target.toFloat()
            // Snap on the first measure so the menu opens at its size.
            scope.launch { if (first) width.snapTo(target.toFloat()) else width.animateTo(target.toFloat(), MENU_GROWTH) }
        }
        val now = if (first || width.value < 0f) target else width.value.roundToInt().coerceIn(constraints.minWidth, constraints.maxWidth)
        val placeable = measurable.measure(constraints.copy(minWidth = now, maxWidth = now))
        layout(now, placeable.height) { placeable.place(0, 0) }
    }
}

@Composable
private fun Line() = Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(appColors.border))

/** A menu row. Without an icon its space is kept so titles line up. */
@Composable
private fun Item(icon: Int?, title: String, checked: Boolean = false, tint: Color = appColors.foreground, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().height(40.dp).pressable(onClick, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (icon != null) AppIcon(icon, tint = tint, size = 16.dp) else Box(Modifier.size(16.dp))
        Text(title, style = AppType.sm, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (checked) AppIcon(R.drawable.ic_check, tint = colors.primary, size = 16.dp)
        else Box(Modifier.size(16.dp))
    }
}
