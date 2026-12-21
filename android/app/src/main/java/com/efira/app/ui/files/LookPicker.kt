package com.efira.app.ui.files

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.SiteColor
import com.efira.app.core.SiteLook
import com.efira.app.core.SiteNetwork
import com.efira.app.core.SiteShape
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.modem.ColorDialog
import com.efira.app.ui.modem.opaque
import com.efira.app.ui.modem.over
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay

/**
 * The choice of how [network]'s sites are drawn, unfolded while there is one: a colour, a shape, or its own look again
 * ([onLook] with null). Every pick shows at once, on the map and in the lists. [below]: room to leave under it as it
 * scrolls into view, for what floats over the page there.
 */
@Composable
internal fun LookPicker(network: SiteNetwork?, onLook: (SiteNetwork, SiteLook?) -> Unit, modifier: Modifier = Modifier, below: Dp = 0.dp) {
    // Kept while it folds away.
    var last by remember { mutableStateOf(network) }
    if (network != null) last = network
    val open = network != null
    val intoView = remember { BringIntoViewRequester() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val belowPx = with(LocalDensity.current) { below.toPx() }
    LaunchedEffect(open) {
        if (!open) return@LaunchedEffect
        // The menu or sheet around it can scroll as far as it has unfolded.
        delay(UNFOLD_MS.toLong())
        intoView.bringIntoView(Rect(0f, 0f, size.width.toFloat(), size.height + belowPx))
    }
    AnimatedVisibility(open, Modifier.bringIntoViewRequester(intoView).onSizeChanged { size = it }, enter = expandVertically(tween(UNFOLD_MS)) + fadeIn(tween(UNFOLD_MS)), exit = shrinkVertically(tween(UNFOLD_MS)) + fadeOut(tween(PICK_MS))) {
        last?.let { shown -> Choices(shown, { onLook(shown, it) }, modifier) }
    }
}

@Composable
private fun Choices(network: SiteNetwork, onLook: (SiteLook?) -> Unit, modifier: Modifier) {
    val colors = appColors
    val look = lookOf(network)
    val title = network.title ?: stringResource(R.string.file_network_other)
    var asking by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier.fillMaxWidth().clip(shape).background(colors.muted.copy(alpha = 0.5f)).border(1.dp, colors.input, shape).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TurningMark(look, size = 20.dp)
            AnimatedContent(title, Modifier.weight(1f), transitionSpec = { fadeIn(tween(PICK_MS)) togetherWith fadeOut(tween(PICK_MS)) }, contentAlignment = Alignment.CenterStart, label = "look title") {
                Text(it, style = AppType.smMedium, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            AnimatedVisibility(look != network.ownLook, enter = fadeIn(tween(PICK_MS)), exit = fadeOut(tween(PICK_MS))) {
                SetButton(stringResource(R.string.file_look_own), { onLook(null) }, kind = BtnKind.GHOST, size = BtnSize.SM, icon = R.drawable.ic_undo)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (row in SiteColor.entries.chunked(COLORS_PER_ROW)) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (color in row) Swatch(color.rgb, look.rgb == color.rgb, Modifier.weight(1f)) { onLook(look.copy(rgb = color.rgb)) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (each in SiteShape.entries) ShapeTile(look.copy(shape = each), look.shape == each, Modifier.weight(1f)) { onLook(look.copy(shape = each)) }
        }
        SetButton(
            look.hex.removePrefix("#"), { asking = true }, Modifier.fillMaxWidth(), size = BtnSize.SM, icon = R.drawable.ic_edit,
            selected = SiteColor.entries.none { it.rgb == look.rgb },
        )
    }
    if (asking) {
        ColorDialog(
            title, opaque(look.rgb),
            { color ->
                onLook(look.copy(rgb = color.toArgb() and 0xFFFFFF))
                asking = false
            },
            { asking = false },
        )
    }
}

@Composable
private fun Swatch(rgb: Int, picked: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val ring = appColors.foreground
    val ink = opaque(rgb)
    val shown by animateFloatAsState(if (picked) 1f else 0f, tween(PICK_MS), label = "swatch")
    Box(
        modifier.aspectRatio(1f).semantics {
            contentDescription = "%06X".format(rgb)
            selected = picked
        }.pressable(onClick, shape = CircleShape, pressedScale = 0.88f).drawBehind {
            val radius = size.minDimension / 2
            drawCircle(ink, radius - 4.dp.toPx() * shown)
            drawCircle(ring.copy(alpha = 0.12f + 0.88f * shown), radius - 1.dp.toPx(), style = Stroke((1 + shown).dp.toPx()))
        },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedVisibility(picked, enter = fadeIn(tween(PICK_MS)) + scaleIn(tween(PICK_MS), initialScale = 0.6f), exit = fadeOut(tween(PICK_MS))) {
            AppIcon(R.drawable.ic_check, tint = over(ink), size = 12.dp)
        }
    }
}

@Composable
private fun ShapeTile(look: SiteLook, picked: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = appColors
    val edge by animateColorAsState(if (picked) colors.foreground else colors.foreground.copy(alpha = 0.12f), tween(PICK_MS), label = "shape tile")
    val shape = RoundedCornerShape(8.dp)
    val name = stringResource(SHAPE_NAMES.getValue(look.shape))
    Box(
        modifier.semantics {
            contentDescription = name
            selected = picked
        }.pressable(onClick, shape = shape, pressedScale = 0.92f).height(36.dp).border(1.5.dp, edge, shape),
        contentAlignment = Alignment.Center,
    ) { TurningMark(look, size = 20.dp) }
}

private val SHAPE_NAMES = mapOf(
    SiteShape.DIAMOND to R.string.file_shape_diamond,
    SiteShape.SQUARE to R.string.file_shape_square,
    SiteShape.TRIANGLE to R.string.file_shape_triangle,
    SiteShape.WEDGE to R.string.file_shape_wedge,
    SiteShape.HEXAGON to R.string.file_shape_hexagon,
    SiteShape.STAR to R.string.file_shape_star,
)

private const val COLORS_PER_ROW = 7
private const val UNFOLD_MS = 220
private const val PICK_MS = 160
