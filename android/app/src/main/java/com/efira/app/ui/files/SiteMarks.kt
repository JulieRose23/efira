package com.efira.app.ui.files

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.CellFiles
import com.efira.app.core.FileSite
import com.efira.app.core.NetworkLooks
import com.efira.app.core.NetworkShare
import com.efira.app.core.SiteLook
import com.efira.app.core.SiteNetwork
import com.efira.app.core.SiteShape
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** How [network]'s sites are drawn now: as chosen in the app, else its own look. */
@Composable
internal fun lookOf(network: SiteNetwork): SiteLook {
    val chosen by NetworkLooks.chosen.collectAsStateWithLifecycle()
    return chosen[network.key] ?: network.ownLook
}

/**
 * The mark of a [network]'s site as drawn on the map (map/FileSites.kt); [hollow] for one with only 2G and 3G, [pale] for
 * one whose place is approximate.
 */
@Composable
internal fun FileMark(network: SiteNetwork, hollow: Boolean, size: Dp = 16.dp, pale: Boolean = false) {
    val look = lookOf(network)
    val ink by animateFloatAsState(if (pale) PALE else 1f, tween(TURN_MS), label = "mark ink")
    Canvas(Modifier.size(size)) { mark(outline(look.shape), Color(0xFF000000.toInt() or look.rgb), hollow, ink) }
}

@Composable
internal fun FileMark(site: FileSite, size: Dp) = FileMark(site.network, site.hollow, size, site.pale)

/** A mark that turns into another as [look] changes: for where looks are chosen. */
@Composable
internal fun TurningMark(look: SiteLook, size: Dp, hollow: Boolean = false, pale: Boolean = false) {
    val ink by animateFloatAsState(if (pale) PALE else 1f, tween(TURN_MS), label = "mark ink")
    val color by animateColorAsState(Color(0xFF000000.toInt() or look.rgb), tween(TURN_MS), label = "mark colour")
    var from by remember { mutableStateOf(look.shape) }
    var to by remember { mutableStateOf(look.shape) }
    val turned = remember { Animatable(1f) }
    LaunchedEffect(look.shape) {
        if (look.shape == to) return@LaunchedEffect
        turned.snapTo(0f)
        from = to
        to = look.shape
        turned.animateTo(1f, tween(TURN_MS))
    }
    Canvas(Modifier.size(size)) { mark(if (turned.value < 1f) between(from, to, turned.value) else outline(to), color, hollow, ink) }
}

/** [path] is in the units of [SiteShape.corners]. */
private fun DrawScope.mark(path: FloatArray, color: Color, hollow: Boolean, ink: Float) {
    // A triangle's and a star's corners are farther out than the diamond's.
    val unit = size.width * 0.4f
    val drawn = Path()
    for (at in path.indices step 2) {
        val x = center.x + path[at] * unit
        val y = center.y + path[at + 1] * unit
        if (at == 0) drawn.moveTo(x, y) else drawn.lineTo(x, y)
    }
    drawn.close()
    drawPath(drawn, (if (hollow) Color(0xE60B0F12) else color).let { it.copy(alpha = it.alpha * ink) })
    drawPath(drawn, if (hollow) color else Color.White, style = Stroke(width = size.width * (if (hollow) 0.15f else 0.09f), join = StrokeJoin.Round))
}

private fun outline(shape: SiteShape): FloatArray = shape.corners

/** The shape a [share] of the way from one to the other: the edges' distances from the middle blend, ray by ray. */
private fun between(from: SiteShape, to: SiteShape, share: Float): FloatArray {
    val start = REACHES.getValue(from)
    val end = REACHES.getValue(to)
    return FloatArray(RAYS * 2) { at ->
        val ray = at / 2
        val reach = start[ray] + (end[ray] - start[ray]) * share
        val angle = 2 * PI * ray / RAYS
        (reach * if (at % 2 == 0) sin(angle) else -cos(angle)).toFloat()
    }
}

private const val RAYS = 120

/** How far a shape reaches along each of [RAYS] rays from its middle, the first one up, clockwise. */
private val REACHES: Map<SiteShape, FloatArray> by lazy {
    SiteShape.entries.associateWith { shape ->
        val corners = shape.corners
        FloatArray(RAYS) { ray ->
            val x = sin(2 * PI * ray / RAYS)
            val y = -cos(2 * PI * ray / RAYS)
            var reach = 0.0
            for (at in corners.indices step 2) {
                val fromX = corners[at].toDouble()
                val fromY = corners[at + 1].toDouble()
                val sideX = corners[(at + 2) % corners.size] - fromX
                val sideY = corners[(at + 3) % corners.size] - fromY
                val across = x * sideY - y * sideX
                if (abs(across) < 1e-9) continue
                val along = (fromX * y - fromY * x) / across
                val far = (fromX * sideY - fromY * sideX) / across
                if (along in -1e-6..1 + 1e-6 && far > reach) reach = far
            }
            reach.toFloat()
        }
    }
}

/** The marks of a file's largest networks, one over the edge of the next; one grey mark while it is not read. */
@Composable
internal fun NetworkMarks(networks: List<NetworkShare>?, size: Dp) {
    val chosen by NetworkLooks.chosen.collectAsStateWithLifecycle()
    val looks = remember(networks, chosen) { NetworkShare.merge(networks.orEmpty()).map { it.network.look }.distinct().take(MARKS).ifEmpty { listOf(SiteLook.UNKNOWN) } }
    Row(Modifier.animateContentSize(tween(TURN_MS)), horizontalArrangement = Arrangement.spacedBy(size * -0.3f)) {
        looks.forEachIndexed { at, look -> Box(Modifier.zIndex((MARKS - at).toFloat())) { TurningMark(look, size) } }
    }
}

/** Whether [NetworkLegend] has networks to show for [kept]. */
internal fun hasLegend(kept: List<CellFiles.Entry>): Boolean = kept.any { entry -> entry.enabled && entry.data?.networks.orEmpty().any { it.network.title != null } }

/** Opens and closes the choice of looks of a [NetworkLegend] whose button stands elsewhere, as in its title row. */
@Composable
internal fun LooksButton(choosing: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val tint by animateColorAsState(if (choosing) colors.primary else colors.mutedForeground, tween(TURN_MS), label = "looks button")
    val fill by animateColorAsState(if (choosing) colors.primary.copy(alpha = 0.16f) else Color.Transparent, tween(TURN_MS), label = "looks fill")
    Box(
        modifier.size(32.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f).background(fill, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(R.drawable.ic_palette, tint = tint, size = 16.dp, description = stringResource(R.string.files_looks))
    }
}

/**
 * What the marks' colours and shapes mean: the networks of the files that are on, the largest first. A tap on one takes
 * it off the map and back, a long press leaves it alone there; the looks button opens the choice of their looks, and
 * while it is open a tap on one chooses whose. The button is the last chip, or with [choosing] the caller's
 * ([LooksButton]). [below] as in [LookPicker].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NetworkLegend(files: CellFiles, kept: List<CellFiles.Entry>, modifier: Modifier = Modifier, below: Dp = 0.dp, choosing: Boolean? = null) {
    val chosen by NetworkLooks.chosen.collectAsStateWithLifecycle()
    val hidden by files.hidden.collectAsStateWithLifecycle()
    val networks = remember(kept, chosen) { NetworkShare.merge(kept.filter { it.enabled }.flatMap { it.data?.networks.orEmpty() }).map { it.network } }
    val named = networks.any { it.title != null }
    // Kept for the way out.
    val last = remember { arrayOf(networks) }
    if (named) last[0] = networks
    var all by remember { mutableStateOf(false) }
    var ownChoosing by remember { mutableStateOf(false) }
    val picking = choosing ?: ownChoosing
    // The network whose look is being chosen, by its key, the first until one is tapped; kept for the next time.
    var tapped by remember { mutableStateOf<String?>(null) }
    val whose = tapped?.takeIf { key -> networks.any { it.key == key } } ?: networks.firstOrNull()?.key
    AnimatedVisibility(named, enter = fadeIn(tween(200)) + expandVertically(tween(220)), exit = fadeOut(tween(140)) + shrinkVertically(tween(200))) {
        Column(modifier) {
            FlowRow(
                Modifier.animateContentSize(tween(220)), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                val most = if (all) LEGEND_ALL else LEGEND
                for (network in last[0].take(most)) {
                    val key = network.key
                    LegendChip(
                        network, shown = key !in hidden, chosen = picking && whose == key,
                        onClick = { if (picking) tapped = key else files.setHidden(if (key in hidden) hidden - key else hidden + key) },
                        onLongClick = {
                            val others = networks.map { it.key }.toSet() - key
                            files.setHidden(if (key !in hidden && hidden.containsAll(others)) hidden - others else hidden - key + others)
                        },
                    )
                }
                val more = last[0].size - most
                if (more > 0) LegendButton(false, { all = true }) { Text("+$more", style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.padding(horizontal = 8.dp)) }
                if (choosing == null) LegendButton(ownChoosing, { ownChoosing = !ownChoosing }) {
                    AppIcon(R.drawable.ic_palette, Modifier.padding(horizontal = 7.dp), tint = if (ownChoosing) appColors.primary else appColors.mutedForeground, size = 15.dp, description = stringResource(R.string.files_looks))
                }
            }
            LookPicker(last[0].firstOrNull { picking && it.key == whose }, files::setLook, Modifier.padding(top = 8.dp), below)
        }
    }
}

/** A network in the legend, faint while it is not [shown] on the map. */
@Composable
private fun LegendChip(network: SiteNetwork, shown: Boolean, chosen: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val colors = appColors
    val edge by animateColorAsState(colors.foreground.copy(alpha = if (chosen) 0.7f else if (shown) 0f else 0.14f), tween(TURN_MS), label = "legend chip")
    val ink by animateFloatAsState(if (shown) 1f else 0.4f, tween(TURN_MS), label = "legend ink")
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.semantics { toggleableState = ToggleableState(shown) }
            .pressable(onClick, shape = shape, role = Role.Checkbox, pressedScale = 0.96f, onLongClick = onLongClick).height(28.dp)
            .background(colors.muted.copy(alpha = (if (colors.isDark) 0.6f else 0.8f) * ((ink - 0.4f) / 0.6f)), shape).border(1.dp, edge, shape)
            .padding(start = 7.dp, end = 9.dp).graphicsLayer { alpha = ink },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        TurningMark(lookOf(network), size = 13.dp)
        Text(network.title ?: stringResource(R.string.file_network_other), style = AppType.xs, color = colors.foreground, maxLines = 1)
    }
}

@Composable
private fun LegendButton(on: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    val fill by animateColorAsState(if (on) colors.primary.copy(alpha = 0.16f) else colors.muted.copy(alpha = if (colors.isDark) 0.6f else 0.8f), tween(TURN_MS), label = "legend button")
    Box(Modifier.pressable(onClick, shape = shape, pressedScale = 0.94f).height(28.dp).background(fill, shape), contentAlignment = Alignment.Center) { content() }
}

/** A mark turning into another, ms. */
private const val TURN_MS = 200

/** How much of its colour an approximate site's mark keeps. */
private const val PALE = 0.4f
private const val MARKS = 3
private const val LEGEND = 10

/** A file of the whole world has hundreds. */
private const val LEGEND_ALL = 60
