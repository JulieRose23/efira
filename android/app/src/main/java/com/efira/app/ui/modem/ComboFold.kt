package com.efira.app.ui.modem

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import com.efira.app.ui.components.longScreenshotTaken
import kotlin.math.roundToInt

/**
 * Collapses a combination list's header while the list scrolls towards its end, and restores it on scrolling back,
 * overscrolling at the top, or a restart from the top. The header's parts live in different composables, so each
 * collapses itself with [folding]; the sheet's column headers stay.
 */
@Stable
internal class ComboFold(private val turnPx: Float) {
    var folded by mutableStateOf(false)
        private set

    /** True during a long screenshot so programmatic capture scrolling does not collapse or expand the header. */
    var frozen: Boolean = false

    /** 1 header shown, 0 collapsed; follows [folded]. */
    val shown = Animatable(1f)

    /** Scroll distance in one direction since it last reversed, px; negative towards the end. */
    private var run = 0f

    /** Counts only real scrolling, so a list too short to scroll never collapses its header. */
    val connection = object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (frozen) return Offset.Zero
            val moved = consumed.y
            if (moved != 0f) {
                if (moved < 0f != run < 0f) run = 0f
                run += moved
                if (run <= -turnPx) folded = true else if (run >= turnPx) folded = false
            } else if (available.y > 0f) {
                folded = false
            }
            return Offset.Zero
        }
    }

    /** The list restarts from the top (a filter, a sort): the whole header returns. */
    fun open() {
        folded = false
        run = 0f
    }
}

@Composable
internal fun rememberComboFold(): ComboFold {
    val turn = with(LocalDensity.current) { FOLD_AFTER.toPx() }
    val fold = remember { ComboFold(turn) }
    val captured = longScreenshotTaken()
    SideEffect { fold.frozen = captured }
    val focus = LocalFocusManager.current
    LaunchedEffect(fold.folded) {
        // The search field collapses with the header, so drop its focus and keyboard.
        if (fold.folded) focus.clearFocus()
        fold.shown.animateTo(if (fold.folded) 0f else 1f, tween(FOLD_MS, easing = FastOutSlowInEasing))
    }
    return fold
}

/**
 * A part of the collapsing header: height and opacity follow [ComboFold.shown], content sliding up under the clip.
 * Read at layout and in the graphics layer, so a collapse frame composes nothing.
 */
internal fun Modifier.folding(fold: ComboFold?): Modifier = if (fold == null) this else this
    .clipToBounds()
    .layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val shown = fold.shown.value
        val height = (placeable.height * shown).roundToInt()
        layout(placeable.width, height) {
            placeable.placeRelativeWithLayer(0, height - placeable.height) { alpha = fold.shown.value }
        }
    }

/** Scroll distance in one direction before the header collapses or returns. */
private val FOLD_AFTER = 24.dp

/** Collapse duration, ms. */
private const val FOLD_MS = 240
