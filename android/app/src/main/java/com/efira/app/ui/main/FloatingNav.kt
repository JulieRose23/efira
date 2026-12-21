package com.efira.app.ui.main

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.efira.app.ui.components.pressTint
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import com.efira.app.R
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.hiddenInLongScreenshot
import com.efira.app.ui.modem.iconPaths
import com.efira.app.ui.modem.lensBar
import com.efira.app.ui.modem.lensDrag
import com.efira.app.ui.modem.lensRow
import com.efira.app.ui.modem.lensStop
import com.efira.app.ui.modem.rememberGlassLens
import com.efira.app.ui.theme.appColors
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.graphicsLayer

const val MODEM = "modem"

private const val MODEM_MAP = "modem_map"
private const val MODEM_FORCING = "modem_forcing"
private const val MODEM_INFO = "modem_info"

private const val GEAR = "gear"

// Overdamped, so pills slide without overshoot.
private fun <T> fluid(): FiniteAnimationSpec<T> = spring(dampingRatio = 1.08f, stiffness = 650f)
private val EASE_OUT = CubicBezierEasing(0f, 0f, 0.58f, 1f)
private fun <T> shell(): FiniteAnimationSpec<T> = tween(120, easing = EASE_OUT)

/**
 * The floating navigation bar; the current button's pill is a draggable GlassLens. It never hides by itself: it is the
 * only navigation.
 */
@Composable
fun FloatingNav(
    onModem: () -> Unit,
    /** Distance from the bottom of the screen. */
    barBottom: Dp,
    modifier: Modifier = Modifier,
    /** The modem sections: which one is shown and which are available. */
    modemNav: com.efira.app.ui.modem.ModemNav? = null,
    settingsActive: Boolean = false,
    onGear: () -> Unit = {},
    /** Called before a section switch; the caller closes Settings. */
    onSection: () -> Unit = {},
    // Screenshot shutter (ui/shot)
    shutter: com.efira.app.ui.shot.Shutter? = null,
    gearDot: Boolean = false,
) {
    Box(modifier.hiddenInLongScreenshot().fillMaxWidth().padding(bottom = barBottom), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier.onGloballyPositioned { modemNav?.barEnd = (it.positionInRoot().x + it.size.width).toInt() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Bar(onModem, modemNav, settingsActive, onGear, onSection, gearDot = gearDot)
            if (shutter != null) com.efira.app.ui.shot.ShutterButton(shutter)
        }
    }
}

/** The bar itself: 42 dp tall (36 dp buttons, 2 dp padding and a border). */
@Composable
private fun Bar(
    onModem: () -> Unit,
    modemNav: com.efira.app.ui.modem.ModemNav?,
    settingsActive: Boolean,
    onGear: () -> Unit,
    onSection: () -> Unit,
    modifier: Modifier = Modifier,
    gearDot: Boolean = false,
) {
    val colors = appColors
    val current = if (settingsActive) GEAR else when (modemNav?.section) {
        com.efira.app.ui.modem.ModemSection.MAP -> MODEM_MAP
        com.efira.app.ui.modem.ModemSection.FORCING -> MODEM_FORCING
        com.efira.app.ui.modem.ModemSection.INFO -> MODEM_INFO
        else -> MODEM
    }
    fun section(onClick: () -> Unit): (Boolean) -> Unit = {
        onSection()
        onClick()
    }
    // Releasing a drag on the gear can only open Settings; closing takes a tap.
    val modemStop = NavStop(MODEM, iconPaths(R.drawable.ic_on_air), pick = section(onModem))
    val mapStop = NavStop(MODEM_MAP, iconPaths(R.drawable.ic_map), pick = section { modemNav?.section = com.efira.app.ui.modem.ModemSection.MAP })
    val forcingStop = NavStop(MODEM_FORCING, iconPaths(R.drawable.ic_lock), marked = modemNav?.forced == true, pick = section { modemNav?.section = com.efira.app.ui.modem.ModemSection.FORCING })
    val infoStop = NavStop(MODEM_INFO, iconPaths(R.drawable.ic_chip), pick = section { modemNav?.section = com.efira.app.ui.modem.ModemSection.INFO })
    val gearStop = NavStop(GEAR, iconPaths(R.drawable.ic_settings), marked = gearDot, markTint = colors.primary) { tap -> if (tap || !settingsActive) onGear() }
    val lens = rememberGlassLens()
    // Read in composition, not in the effect, so the lens's stops update when the map or Forcing comes or goes.
    val stops = listOfNotNull(
        modemStop,
        mapStop.takeIf { modemNav?.map == true },
        forcingStop.takeIf { modemNav?.forcing == true },
        infoStop.takeIf { modemNav != null },
        gearStop,
    )
    SideEffect {
        lens.take(current)
        lens.stops = stops.map { it.key }
    }
    // Taps and swipes go through lensDrag; this click handler serves keyboards and screen readers.
    @Composable
    fun StopButton(stop: NavStop, description: String) {
        Box(
            Modifier
                .lensStop(lens, stop.key)
                .size(36.dp)
                .clip(CircleShape)
                .clickable(remember { MutableInteractionSource() }, pressTint(), role = Role.Button) { stop.pick(true) }
                .semantics { contentDescription = description }
                .drawBehind { stop.icon.draw(this, center, Size(ICON.toPx(), ICON.toPx()), colors.mutedForeground) },
        ) {
            val mark by animateFloatAsState(if (stop.marked) 1f else 0f, tween(220), label = "nav mark")
            if (mark > 0f) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp).size(6.dp)
                        .graphicsLayer { alpha = mark; scaleX = 0.4f + 0.6f * mark; scaleY = 0.4f + 0.6f * mark }
                        .background(stop.markTint ?: colors.amber, CircleShape),
                )
            }
        }
    }
    Box(
        modifier.lensDrag(lens) { key, tap ->
            stops.firstOrNull { it.key == key }?.pick?.invoke(tap)
        },
    ) {
        Box(Modifier.lensBar(lens).lensRow(lens)) {
            GlassBox(colors.glassPanel, CircleShape, Modifier.insetHighlight(colors.isDark, null), shadow = 12.dp, cached = true) {
                Row(Modifier.padding(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    StopButton(modemStop, stringResource(R.string.nav_open_section, stringResource(R.string.nav_section_modem)))
                    if (modemNav != null) {
                        if (modemNav.map) {
                            Spacer(Modifier.width(2.dp))
                            StopButton(mapStop, stringResource(R.string.nav_open_section, stringResource(R.string.nav_modem_map)))
                        }
                        AnimatedVisibility(
                            modemNav.forcing,
                            enter = expandHorizontally(fluid(), expandFrom = Alignment.Start) + fadeIn(fluid()),
                            exit = shrinkHorizontally(fluid(), shrinkTowards = Alignment.Start) + fadeOut(shell()),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Spacer(Modifier.width(2.dp))
                                StopButton(forcingStop, stringResource(R.string.nav_open_section, stringResource(R.string.nav_modem_forcing)))
                            }
                        }
                        Spacer(Modifier.width(2.dp))
                        StopButton(infoStop, stringResource(R.string.nav_open_section, stringResource(R.string.nav_modem_info)))
                    }
                    Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(20.dp).background(colors.border))
                    StopButton(gearStop, stringResource(R.string.set_open))
                }
            }
            NavLensLayer(lens, stops, Modifier.matchParentSize())
        }
    }
}

/** Draws the glass's inner top highlight; a null [radius] means a pill. */
internal fun Modifier.insetHighlight(dark: Boolean, radius: androidx.compose.ui.unit.Dp?): Modifier = drawWithContent {
    drawContent()
    val stroke = 1.dp.toPx()
    val corner = radius?.toPx() ?: (size.height / 2)
    drawRoundRect(
        androidx.compose.ui.graphics.Brush.verticalGradient(
            0f to Color.White.copy(alpha = if (dark) 0.06f else 0.26f),
            (corner / size.height).coerceIn(0.2f, 0.6f) to Color.Transparent,
        ),
        topLeft = androidx.compose.ui.geometry.Offset(stroke / 2, stroke / 2),
        size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(corner - stroke / 2),
        style = androidx.compose.ui.graphics.drawscope.Stroke(stroke),
    )
}
