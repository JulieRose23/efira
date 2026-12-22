package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.modem.SourceKind
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** The page set on screen, plus the source, L1 flag and pages left out that decide which pages a set has. */
internal data class PageOrderShown(val set: PageSet, val source: SourceKind?, val l1: Boolean, val without: Set<ModemPage> = emptySet())

private val ROW = 44.dp

/** Distance from the list's edge at which a lifted row starts scrolling it. */
private val EDGE = 40.dp

/** The dragged row: the order as it stands under the finger, and the row's top in the list, px. */
private class Lifted(val page: ModemPage, order: List<ModemPage>, top: Float) {
    val order = order.toMutableStateList()
    var top by mutableFloatStateOf(top)
}

/** Reorders the pager's pages. Each mode keeps its own order, as each has its own pages. */
@Composable
internal fun PageOrderSheet(visible: Boolean, onDismiss: () -> Unit, services: EfiraApp.Services, shown: PageOrderShown?, onScreen: ModemPage) {
    val colors = appColors
    // Keeps the set while the sheet folds away, in case the pager is gone (no service, another section).
    val kept = remember { arrayOfNulls<PageOrderShown>(1) }
    if (shown != null) kept[0] = shown
    val at = shown ?: kept[0] ?: return
    val text by services.settings.modemPageOrder.state.collectAsStateWithLifecycle()
    val orders = remember(text) { PageOrders.parse(text) }
    // Resets to the mode on screen once the sheet has closed.
    var picked by remember { mutableStateOf<PageSet?>(null) }
    LaunchedEffect(visible) {
        if (!visible) {
            delay(300)
            picked = null
        }
    }
    val set = picked ?: at.set
    val default = remember(at.source, at.l1, at.without, set) { defaultPages(at.source, set, at.l1) - at.without }
    val saved = ordered(default, orders.of(set))
    fun save(order: List<ModemPage>?) = services.settings.modemPageOrder.set(orders.with(set, order, default).encode())

    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, bottom = 8.dp).height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.page_order_title), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1, modifier = Modifier.weight(1f))
            if (saved != default) SheetIcon(R.drawable.ic_undo, stringResource(R.string.customize_reset)) { save(null) }
        }
        if (at.set != PageSet.PLAIN) {
            // The gap after each pill folds with it, so a pill leaving slides the rest over without a jump.
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 10.dp, bottom = 12.dp)) {
                for (mode in PageSet.MODES) {
                    AnimatedVisibility(
                        pillShown(mode, at.set, picked, orders),
                        enter = fadeIn(tween(200)) + expandHorizontally(tween(220)),
                        exit = fadeOut(tween(150)) + shrinkHorizontally(tween(180)),
                    ) {
                        Box(Modifier.padding(end = 6.dp)) { ChoicePill(mode == set, mode.label, { picked = mode }) }
                    }
                }
            }
        }
        Hairline(colors.border)
        Column(Modifier.weight(1f, fill = false).animateContentSize(tween(220))) {
            key(set) {
                OrderList(saved, { pageTitle(it, set, at.source) }, onScreen.takeIf { set == at.set }, ::save)
            }
        }
    }
}

/** A drag-to-reorder list; the order is saved on release, and a row held near an edge scrolls the list. */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.OrderList(
    saved: List<ModemPage>, title: (ModemPage) -> String, current: ModemPage?, onOrder: (List<ModemPage>) -> Unit,
) {
    val colors = appColors
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val rowPx = with(density) { ROW.toPx() }
    val edgePx = with(density) { EDGE.toPx() }
    val scroll = rememberScrollState()
    var viewport by remember { mutableIntStateOf(0) }
    var lifted by remember { mutableStateOf<Lifted?>(null) }
    // The dropped order until the saved one catches up, so the list doesn't flick back to the old order for a frame.
    var committed by remember { mutableStateOf<List<ModemPage>?>(null) }
    LaunchedEffect(saved) { committed = null }
    val list = lifted?.order ?: committed ?: saved
    // Row gestures outlive the composition that created them, so they read current values through these.
    val currentList by rememberUpdatedState(list)
    val currentSaved by rememberUpdatedState(saved)
    val currentOnOrder by rememberUpdatedState(onOrder)

    // The lifted row takes the slot its middle is over.
    fun settle(drag: Lifted) {
        val from = drag.order.indexOf(drag.page)
        val to = ((drag.top + rowPx / 2) / rowPx).toInt().coerceIn(0, drag.order.lastIndex)
        if (from >= 0 && to != from) {
            drag.order.add(to, drag.order.removeAt(from))
            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        }
    }

    fun lift(page: ModemPage) {
        val order = currentList
        lifted = Lifted(page, order, order.indexOf(page) * rowPx)
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    fun follow(change: PointerInputChange, dy: Float) {
        change.consume()
        val drag = lifted ?: return
        drag.top = (drag.top + dy).coerceIn(0f, drag.order.lastIndex * rowPx)
        settle(drag)
    }

    fun drop(place: Animatable<Float, *>) {
        val drag = lifted ?: return
        scope.launch {
            place.snapTo(drag.top)
            val order = drag.order.toList()
            committed = order
            lifted = null
            if (order != currentSaved) currentOnOrder(order)
            haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
        }
    }

    fun move(page: ModemPage, by: Int) {
        val order = list.toMutableList()
        val from = order.indexOf(page)
        val to = (from + by).coerceIn(0, order.lastIndex)
        if (from < 0 || to == from) return
        order.add(to, order.removeAt(from))
        committed = order
        onOrder(order)
    }

    LaunchedEffect(lifted != null) {
        while (lifted != null) {
            withFrameNanos { }
            val drag = lifted ?: break
            if (scroll.maxValue <= 0 || viewport <= 0) continue
            val inView = drag.top - scroll.value
            val speed = when {
                inView < edgePx -> -(edgePx - inView).coerceAtMost(edgePx) / edgePx * 14f
                inView + rowPx > viewport - edgePx -> (inView + rowPx - (viewport - edgePx)).coerceAtMost(edgePx) / edgePx * 14f
                else -> 0f
            }
            if (speed == 0f) continue
            val moved = scroll.scrollBy(speed)
            if (moved != 0f) {
                drag.top = (drag.top + moved).coerceIn(0f, drag.order.lastIndex * rowPx)
                settle(drag)
            }
        }
    }

    val up = stringResource(R.string.page_order_up)
    val down = stringResource(R.string.page_order_down)
    val grip = stringResource(R.string.page_order_drag)
    Column(Modifier.weight(1f, fill = false).onSizeChanged { viewport = it.height }.verticalScroll(scroll, enabled = lifted == null)) {
        Box(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 12.dp).height(ROW * list.size)) {
            list.forEachIndexed { index, page ->
                key(page) {
                    val place = remember { Animatable(index * rowPx) }
                    val held = lifted?.page == page
                    LaunchedEffect(index, held) {
                        if (!held) place.animateTo(index * rowPx, spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow))
                    }
                    val lift by animateFloatAsState(if (held) 1f else 0f, if (held) tween(120) else tween(220), label = "lift")
                    val on = page == current
                    Row(
                        Modifier
                            .zIndex(if (held) 2f else if (lift > 0f) 1f else 0f)
                            .offset { IntOffset(0, (if (held) lifted?.top ?: place.value else place.value).roundToInt()) }
                            .fillMaxWidth()
                            .height(ROW)
                            .padding(horizontal = 8.dp)
                            .graphicsLayer {
                                val grow = 1f + 0.025f * lift
                                scaleX = grow
                                scaleY = grow
                                shadowElevation = 10.dp.toPx() * lift
                                shape = RoundedCornerShape(12.dp)
                                clip = false
                            }
                            .background(colors.card.copy(alpha = lift), RoundedCornerShape(12.dp))
                            // The grip drags at once, the rest of the row after a long press. One detector for both,
                            // so they never compete for the same pointer.
                            .pointerInput(page) {
                                val gripPx = ROW.toPx()
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val start = if (down.position.x >= size.width - gripPx) {
                                        awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                                    } else {
                                        awaitLongPressOrCancellation(down.id)
                                    } ?: return@awaitEachGesture
                                    lift(page)
                                    follow(start, start.position.y - down.position.y)
                                    drag(start.id) { follow(it, it.positionChange().y) }
                                    drop(place)
                                }
                            }
                            .semantics {
                                customActions = listOf(
                                    CustomAccessibilityAction(up) { move(page, -1); true },
                                    CustomAccessibilityAction(down) { move(page, 1); true },
                                )
                            }
                            .padding(start = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(24.dp).background(if (on) colors.primary else colors.foreground.copy(alpha = if (colors.isDark) 0.09f else 0.06f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "${index + 1}", style = AppType.xsSemibold.copy(fontFeatureSettings = "tnum"),
                                color = if (on) colors.onPrimary else colors.mutedForeground, maxLines = 1,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            title(page), style = if (on) AppType.smMedium else AppType.sm, color = colors.foreground,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                        Box(Modifier.size(ROW), contentAlignment = Alignment.Center) {
                            AppIcon(
                                R.drawable.ic_drag, Modifier.alpha(0.6f + 0.4f * lift), tint = if (held) colors.foreground else colors.mutedForeground,
                                size = 20.dp, description = grip,
                            )
                        }
                    }
                }
            }
        }
    }
}
