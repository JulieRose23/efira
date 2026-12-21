package com.efira.app.ui.files

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.CollectedCell
import com.efira.app.core.NodeKey
import com.efira.app.core.SiteNetwork
import com.efira.app.map.MapEngine
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.roundToInt

/**
 * A site that no file has, being put where it stands: all the eNBs and gNBs [nodes] of its mast go there. [cell] is one of
 * them, with the place known so far.
 */
class PlacingSite(val nodes: Set<NodeKey>, val name: String, val cell: CollectedCell) {
    constructor(cell: CollectedCell) : this(setOf(cell.nodeKey), cell.site, cell)

    val network = SiteNetwork(cell.key.network / 1000, cell.key.network % 1000, cell.operator)
}

/** The pin over the map, its point at [at], px: the map moves under it, and while it does the mark is lifted off. */
@Composable
internal fun SitePin(engine: MapEngine, network: SiteNetwork, at: () -> Offset, modifier: Modifier = Modifier) {
    var moving by remember { mutableStateOf(false) }
    DisposableEffect(engine) {
        var last = engine.cameraPosition()
        val frame = {
            val now = engine.cameraPosition()
            if (now != last) moving = true
            last = now
        }
        val idle = { moving = false }
        engine.addFrameListener(frame)
        engine.addIdleListener(idle)
        onDispose {
            engine.removeFrameListener(frame)
            engine.removeIdleListener(idle)
        }
    }
    val lift by animateFloatAsState(if (moving) 1f else 0f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium), label = "pin lift")
    val look = lookOf(network)
    val color = Color(0xFF000000.toInt() or look.rgb)
    Box(modifier.offset { at().let { IntOffset((it.x - WIDTH.toPx() / 2).roundToInt(), (it.y - HEIGHT.toPx()).roundToInt()) } }.size(WIDTH, HEIGHT + POINT), contentAlignment = Alignment.TopCenter) {
        Canvas(Modifier.size(WIDTH, HEIGHT + POINT)) {
            val point = Offset(size.width / 2, HEIGHT.toPx())
            val top = Offset(point.x, MARK.toPx() / 2 + (1 - lift) * LIFT.toPx())
            drawLine(Color.White, point, top, 4.dp.toPx(), StrokeCap.Round)
            drawLine(color, point, top, 2.dp.toPx(), StrokeCap.Round)
            val radius = (3.5f - lift).dp.toPx()
            drawCircle(Color.White, radius + 1.5.dp.toPx(), point)
            drawCircle(color, radius, point)
        }
        Box(Modifier.graphicsLayer { translationY = (1 - lift) * LIFT.toPx() }) { FileMark(network, hollow = false, size = MARK) }
    }
}

private val WIDTH = 34.dp

/** From the point to the top of the lifted mark. */
private val HEIGHT = 58.dp
private val MARK = 28.dp
private val LIFT = 8.dp

/** Room for the point's own lower half. */
private val POINT = 6.dp

/** What the pin is for, and the ways out. */
@Composable
internal fun SitePlacingBar(site: PlacingSite, onCancel: () -> Unit, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    GlassBox(colors.glassPanel, RoundedCornerShape(16.dp), modifier, shadow = 8.dp, cached = true) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column {
                Text(site.name, style = AppType.lg, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.file_place_hint), style = AppType.sm, color = colors.mutedForeground)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SetButton(stringResource(R.string.file_cancel), onCancel, Modifier.weight(1f))
                SetButton(stringResource(R.string.file_place_done), onDone, Modifier.weight(1f), kind = BtnKind.PRIMARY)
            }
        }
    }
}
