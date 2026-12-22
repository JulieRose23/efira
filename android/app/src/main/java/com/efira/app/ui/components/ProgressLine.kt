package com.efira.app.ui.components

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * A 3 dp line filled to [target] (0–1) of its width, gliding to each new value over [glideMs] (0: at once).
 *
 * A target renewed every 200 ms would keep an ordinary animation running for good, and the whole window (its blurs too)
 * redrawn at the display's rate for a line that moves a fraction of a pixel a frame. So a slow glide goes by steps the
 * eye can tell ([glideFrames]); only a fast one runs at the display's rate. The position is read while drawing: a step
 * neither recomposes nor lays out anything.
 */
@Composable
internal fun ProgressLine(target: Float, color: Color, track: Color, modifier: Modifier = Modifier, glideMs: Int = 250, easing: Easing = LinearEasing) {
    val to = target.coerceIn(0f, 1f)
    val line = remember { LineGlide(to) }
    val density = LocalDensity.current
    LaunchedEffect(line, to, glideMs) { line.glide(to, glideMs, easing, density.density) }
    Spacer(
        modifier
            .fillMaxWidth()
            .height(3.dp)
            .onSizeChanged { line.width = it.width }
            .graphicsLayer()
            .drawBehind {
                drawRoundRect(track, cornerRadius = CornerRadius(size.height / 2))
                val filled = (size.width * line.shown).roundToInt().toFloat()
                if (filled > 0f) drawRoundRect(
                    color, topLeft = Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - filled else 0f, 0f),
                    size = Size(filled, size.height), cornerRadius = CornerRadius(minOf(filled, size.height) / 2),
                )
            },
    )
}

private class LineGlide(first: Float) {
    var shown by mutableFloatStateOf(first)
        private set
    var width = 0

    suspend fun glide(to: Float, ms: Int, easing: Easing, density: Float) {
        val from = shown
        val frames = glideFrames(abs(to - from) * width / density, ms)
        when {
            ms <= 0 || frames == 1 -> Unit
            frames == null -> animate(from, to, animationSpec = tween(ms, easing = easing)) { value, _ -> shown = value }
            else -> for (frame in 1 until frames) {
                shown = from + (to - from) * easing.transform(frame.toFloat() / frames)
                delay((ms / frames).toLong())
            }
        }
        shown = to
    }
}

/** How far a line moves between two frames without a visible step, dp, and how often it is redrawn at most, ms. */
private const val STEP_DP = 0.75f
private const val FRAME_MS = 33

/** Past this much a frame the line would visibly jump, dp. */
private const val JUMP_DP = 3f

/** Frames for a glide of [distance] dp in [ms]; null: too fast for them, at the display's rate. */
internal fun glideFrames(distance: Float, ms: Int): Int? {
    val most = (ms / FRAME_MS).coerceAtLeast(1)
    if (distance / most > JUMP_DP) return null
    return ceil(distance / STEP_DP).toInt().coerceIn(1, most)
}
