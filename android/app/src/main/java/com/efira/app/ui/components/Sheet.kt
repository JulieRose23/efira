package com.efira.app.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.efira.app.ui.settings.coversWhole
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Glass bottom sheet over everything: rounded top corners, up to 85 % height. A tap on the scrim or Back dismisses it.
 */
@Composable
fun GlassModalSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    cornerRadius: Dp = 16.dp,
    /** Draw the grip over the content's top, for a header band that reaches the edge. */
    gripOverContent: Boolean = false,
    /** Extend up to the status bar instead of 85 %, for long text. */
    tall: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val host = LocalModalHost.current
    if (host == null) {
        GlassModalSheetBody(visible, onDismiss, cornerRadius, gripOverContent, tall, content)
        return
    }
    // Drawn by the main screen's [ModalHostLayer] above everything, not inside whatever opened it.
    val body = rememberUpdatedState<@Composable (Boolean) -> Unit> { open -> GlassModalSheetBody(open, onDismiss, cornerRadius, gripOverContent, tall, content) }
    val shown = rememberUpdatedState(visible)
    DisposableEffect(host) {
        val entry = ModalEntry(body, shown)
        host.entries.add(entry)
        onDispose { host.entries.remove(entry) }
    }
}

/** Draws modal sheets above everything on the main screen, unclipped by the card that opens them. */
@Stable
class ModalHost {
    internal val entries = mutableStateListOf<ModalEntry>()

    /** True while a sheet is open, so the screen under it blurs. */
    val anyVisible: Boolean get() = entries.any { it.visible.value }
}

internal class ModalEntry(val body: State<@Composable (Boolean) -> Unit>, val visible: State<Boolean>)

/** Opacity of the black over the screen under an open sheet. */
internal const val MODAL_SHADE = 0.10f

val LocalModalHost = staticCompositionLocalOf<ModalHost?> { null }

/** Draws the open modal sheets; place it last on the main screen so they cover everything. */
@Composable
fun ModalHostLayer(host: ModalHost) {
    // Visibility is read here from its state, not only through the body lambda: an update of that lambda from a pager
    // page's subcomposition does not always recompose this layer, which would leave the screen blurred with no sheet.
    host.entries.forEach { entry -> key(entry) { entry.body.value(entry.visible.value) } }
}

@Composable
private fun GlassModalSheetBody(visible: Boolean, onDismiss: () -> Unit, cornerRadius: Dp, gripOverContent: Boolean, tall: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val colors = appColors
    val density = LocalDensity.current
    // Registered when the sheet opens, not just enabled: Back goes to the last registered handler, and a sheet composed
    // from the start (e.g. a settings file's) would otherwise lose it to the page beneath. Handlers its content
    // registers (a step back inside it) still come later.
    if (visible) BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        // The scrim fades over 100 ms; the sheet rises 40 dp while fading in over 200 ms.
        AnimatedVisibility(visible, enter = fadeIn(tween(100)), exit = fadeOut(tween(100))) {
            Box(
                Modifier
                    .fillMaxSize()
                    // 10 % black over the blurred screen (the main screen applies the blur).
                    .background(Color.Black.copy(alpha = MODAL_SHADE))
                    .clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(200, easing = FastOutSlowInEasing)) { with(density) { 40.dp.roundToPx() } } + fadeIn(tween(200, easing = FastOutSlowInEasing)),
            exit = slideOutVertically(tween(200, easing = FastOutSlowInEasing)) { with(density) { 40.dp.roundToPx() } } + fadeOut(tween(200, easing = FastOutSlowInEasing)),
        ) {
            BoxWithConstraints(coversWhole()) {
                val drag = remember { Animatable(0f) }
                val scope = rememberCoroutineScope()
                val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                GlassBox(
                    colors.glassSheet,
                    RoundedCornerShape(topStart = cornerRadius, topEnd = cornerRadius),
                    Modifier
                        .offset { IntOffset(0, drag.value.roundToInt()) }
                        .fillMaxWidth()
                        .heightIn(max = if (tall) maxHeight - topInset - 12.dp else maxHeight * 0.85f)
                        .draggable(
                            rememberDraggableState { delta -> scope.launch { drag.snapTo((drag.value + delta).coerceAtLeast(0f)) } },
                            Orientation.Vertical,
                            onDragStopped = { velocity ->
                                if (drag.value > 140f || velocity > 1200f) onDismiss() else drag.animateTo(0f, spring(dampingRatio = 0.8f))
                            },
                        ),
                    shadow = 8.dp,
                ) {
                    Box {
                        Column(Modifier.clearOfSides().padding(top = if (gripOverContent) 0.dp else 14.dp, bottom = bottomInset)) { content() }
                        // Grip handle over the top edge, without pushing content down.
                        Box(Modifier.align(Alignment.TopCenter).padding(top = 4.dp).width(36.dp).height(4.dp).background(colors.mutedForeground.copy(alpha = 0.3f), RoundedCornerShape(2.dp)))
                    }
                }
            }
        }
    }
}
