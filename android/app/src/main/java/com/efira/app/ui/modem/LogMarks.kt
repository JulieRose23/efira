package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import com.efira.app.ui.components.GlassBox
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.flowWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.map.MapEngine
import com.efira.app.map.ModemTrack
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.ModemState
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.log.ModemSession
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.easedListHeight
import com.efira.app.ui.components.easedRow
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.SwitchRow
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** The cursor stands on a mark this close to it: a seek lands exactly, a held reading within a second. */
private const val ON_MARK_MS = 600L

/** Index of the mark the cursor at [at] stands on; −1 for none. */
private fun markAt(marks: List<Long>, at: Long): Int = marks.indexOfFirst { abs(it - at) < ON_MARK_MS }

/** Whether a new mark can be put at [at]: none of [marks] is too near ([ModemSession.mark]). */
private fun markable(marks: List<Long>, at: Long): Boolean = marks.none { abs(it - at) < ModemSession.MARK_NEAR_MS }

/** Steps through [marks] around [at]; [onAdd] marks the moment past the last one, null in a log that is only read. */
@Composable
internal fun MarksChip(marks: List<Long>, at: Long, modifier: Modifier = Modifier, onGo: (Long) -> Unit, onList: () -> Unit, onAdd: (() -> Unit)?) {
    val colors = appColors
    val shape = CircleShape
    // The last marks there were, for the count on its way out.
    val last = remember { arrayOf(marks) }
    if (marks.isNotEmpty()) last[0] = marks
    AnimatedContent(
        marks.isEmpty(), modifier,
        transitionSpec = { fadeIn(tween(MARK_FADE_MS)) togetherWith fadeOut(tween(MARK_FADE_MS)) using SizeTransform(clip = false) },
        contentAlignment = Alignment.CenterStart,
        label = "marks-chip",
    ) { none ->
        Row(
            Modifier.height(CHIP).background(colors.foreground.copy(alpha = 0.06f), shape),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (none) {
                Row(
                    Modifier.height(CHIP).pressable({ onAdd?.invoke() }, shape = shape, pressedScale = 0.95f).padding(start = 9.dp, end = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AppIcon(R.drawable.ic_flag, tint = colors.foreground, size = CHIP_FLAG)
                    Text(stringResource(R.string.modem_mark_add), style = CHIP_TEXT, color = colors.foreground, maxLines = 1)
                }
            } else {
                val known = marks.ifEmpty { last[0] }
                val on = markAt(known, at)
                val before = known.lastOrNull { it < at - ON_MARK_MS }
                val after = known.firstOrNull { it > at + ON_MARK_MS }
                ChipArrow(R.drawable.ic_arrow_left, stringResource(R.string.modem_mark_previous), before?.let { { onGo(it) } })
                Row(
                    Modifier.height(CHIP).pressable(onList, shape = RoundedCornerShape(8.dp), pressedScale = 0.95f).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    val lit by animateFloatAsState(if (on >= 0) 1f else 0f, tween(MARK_FADE_MS), label = "mark-on")
                    val ink = lerp(colors.foreground, colors.primary, lit)
                    AppIcon(R.drawable.ic_flag, tint = ink, size = CHIP_FLAG, description = stringResource(R.string.modem_marks_open))
                    AnimatedContent(
                        if (on >= 0) "${on + 1}/${known.size}" else "${known.size}",
                        transitionSpec = { fadeIn(tween(MARK_FADE_MS)) togetherWith fadeOut(tween(MARK_FADE_MS)) using SizeTransform(clip = false) },
                        label = "mark-count",
                    ) { text -> Text(text, style = CHIP_TEXT, color = ink, maxLines = 1) }
                }
                AnimatedContent(
                    after == null && onAdd != null,
                    transitionSpec = {
                        fadeIn(tween(MARK_FADE_MS)) + scaleIn(tween(MARK_FADE_MS), initialScale = 0.5f) togetherWith
                            fadeOut(tween(MARK_FADE_MS)) + scaleOut(tween(MARK_FADE_MS), targetScale = 0.5f)
                    },
                    label = "mark-next",
                ) { add ->
                    if (add) ChipArrow(R.drawable.ic_plus, stringResource(R.string.modem_mark_add), onAdd?.takeIf { markable(marks, at) })
                    else ChipArrow(R.drawable.ic_arrow_right, stringResource(R.string.modem_mark_next), after?.let { { onGo(it) } })
                }
            }
        }
    }
}

@Composable
private fun ChipArrow(icon: Int, description: String, onClick: (() -> Unit)?) {
    val colors = appColors
    val shown by animateFloatAsState(if (onClick != null) 1f else 0.3f, tween(MARK_FADE_MS), label = "mark-arrow")
    Box(
        Modifier.size(CHIP).pressable({ onClick?.invoke() }, enabled = onClick != null, shape = CircleShape, pressedScale = 0.9f)
            .graphicsLayer { alpha = shown },
        contentAlignment = Alignment.Center,
    ) { AppIcon(icon, tint = colors.foreground, size = 15.dp, description = description) }
}

/** The chip's height and its arrows' side; touches just above and below count too (minimum touch target), up to the timeline's. */
private val CHIP = 25.dp
private val CHIP_FLAG = 14.dp
private val CHIP_TEXT = AppType.xsSemibold.copy(fontSize = 13.sp)
private const val MARK_FADE_MS = 180

/**
 * The marks of [session]; they can be added and removed only in the log being recorded ([live]). [at] is the held
 * moment, or null when live (a new mark takes now, and choosing a mark holds the live session there).
 */
@Composable
internal fun MarksSheet(visible: Boolean, session: ModemSession, at: Long?, live: Boolean, services: EfiraApp.Services, onDismiss: () -> Unit) {
    val colors = appColors
    val player = services.modemPlayer
    val revision by services.modem.revision.collectAsStateWithLifecycle()
    val marks = remember(session, revision) { session.marks() }
    val onHold by services.settings.modemMarkOnHold.state.collectAsStateWithLifecycle()
    // Live (at == null): re-check once the latest mark ages past MARK_NEAR_MS.
    val canMark by produceState(markable(marks, at ?: System.currentTimeMillis()), visible, marks, at) {
        if (at != null) {
            value = markable(marks, at)
            return@produceState
        }
        while (true) {
            val now = System.currentTimeMillis()
            val ok = markable(marks, now)
            value = ok
            if (ok || !visible) break
            val wait = marks.maxOfOrNull { it + ModemSession.MARK_NEAR_MS - now } ?: break
            delay(wait.coerceAtLeast(16L))
        }
    }
    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.modem_marks), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground)
            AnimatedContent(marks.size, transitionSpec = { fadeIn(tween(MARK_FADE_MS)) togetherWith fadeOut(tween(MARK_FADE_MS)) using SizeTransform(clip = false) }, label = "marks-count") { count ->
                Text(if (count > 0) "  $count" else "", style = AppType.base, color = colors.mutedForeground)
            }
            Spacer(Modifier.weight(1f))
            if (live) {
                AppButton(
                    stringResource(R.string.modem_mark_add),
                    {
                        services.modem.mark(session, at ?: System.currentTimeMillis())
                        onDismiss()
                    },
                    kind = ButtonKind.OUTLINE, icon = R.drawable.ic_flag, enabled = canMark, height = 34.dp, iconGap = 8.dp, contentPadding = PaddingValues(horizontal = 12.dp),
                )
            }
        }
        Hairline(colors.border)
        val start = session.firstReadingAt ?: session.firstAt
        val list = rememberLazyListState()
        LaunchedEffect(list) {
            val target = if (at != null) markAt(marks, at) else marks.lastIndex
            if (target < 0) return@LaunchedEffect
            snapshotFlow { list.layoutInfo.visibleItemsInfo }.first { it.isNotEmpty() }
            if (list.layoutInfo.visibleItemsInfo.none { it.index == target }) list.scrollToItem(target)
        }
        LazyColumn(Modifier.weight(1f, fill = false).easedListHeight(list), state = list) {
            items(marks.size, key = { marks[it] }) { index ->
                val mark = marks[index]
                MarkRow(
                    index + 1, mark, start, at != null && markAt(marks, at) == index, session, services,
                    onGo = {
                        if (player.cursor.value == null) player.hold(mark) else player.seek(mark)
                        onDismiss()
                    },
                    onRemove = if (live) ({ services.modem.unmark(session, mark) }) else null,
                    modifier = easedRow(),
                )
            }
            if (marks.isEmpty()) item(key = "none") {
                Text(
                    stringResource(if (live) R.string.modem_marks_none_live else R.string.modem_marks_none), style = AppType.xs, color = colors.mutedForeground,
                    modifier = easedRow().padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }
        }
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
        SwitchRow(stringResource(R.string.modem_mark_on_hold), stringResource(R.string.modem_mark_on_hold_hint), onHold) { services.settings.modemMarkOnHold.set(it) }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun MarkRow(
    number: Int, mark: Long, start: Long, here: Boolean, session: ModemSession, services: EfiraApp.Services,
    onGo: () -> Unit, onRemove: (() -> Unit)?, modifier: Modifier = Modifier,
) {
    val colors = appColors
    val lit by animateFloatAsState(if (here) 1f else 0f, tween(MARK_FADE_MS), label = "mark-here")
    // What the pages showed then; worked out off the main thread, as it unpacks the reading.
    val shown by produceState<String?>(null, session, mark) {
        value = withContext(Dispatchers.Default) { runCatching { markLine(services.modemPlayer.stateAt(session, mark), eventBefore(session, mark)) }.getOrNull() }
    }
    val noService = stringResource(R.string.modem_mark_no_service)
    Row(
        modifier.fillMaxWidth().background(colors.primary.copy(alpha = 0.08f * lit)).pressable(onGo, shape = RectangleShape, pressedScale = 1f)
            .padding(start = 16.dp, end = 6.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(28.dp).background(lerp(colors.foreground.copy(alpha = 0.06f), colors.primary, lit), CircleShape), contentAlignment = Alignment.Center) {
            AnimatedContent(number, transitionSpec = { fadeIn(tween(MARK_FADE_MS)) togetherWith fadeOut(tween(MARK_FADE_MS)) }, label = "mark-number") { shownNumber ->
                Text("$shownNumber", style = AppType.xsSemibold, color = lerp(colors.foreground, colors.onPrimary, lit))
            }
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(replayClock(mark), style = AppType.smMedium, color = colors.foreground)
                Text("  +" + duration((mark - start).coerceAtLeast(0)), style = AppType.xs, color = colors.mutedForeground)
            }
            AnimatedContent(
                shown, transitionSpec = { fadeIn(tween(MARK_FADE_MS)) togetherWith fadeOut(tween(MARK_FADE_MS)) using SizeTransform(clip = false) },
                contentAlignment = Alignment.CenterStart, label = "mark-line",
            ) { line ->
                Text(line?.ifEmpty { noService } ?: " ", style = AppType.xs, color = colors.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (onRemove != null) {
            Box(Modifier.size(40.dp).pressable(onRemove, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_delete, tint = colors.mutedForeground, size = 17.dp, description = stringResource(R.string.modem_mark_remove))
            }
        }
    }
}

/**
 * Each SIM in service at a mark: its mode, band and level, "LTE 2xCA · B3 · −98 dBm" (numbered when two), then the
 * event just before; empty for no service.
 */
private fun markLine(state: ModemState, event: String?): String {
    val sims = state.sims.filter { it.primary != null }
    val parts = sims.map { sim ->
        val title = modeTitle(sim, state.source)?.let { listOfNotNull(it.mode, it.aggregation).joinToString(" ") }
        val cell = shownCell(sim)
        val band = cell?.let { if (it.rat == Rat.GSM) gsmBandShort(it.arfcn, it.mcc) else it.bandName?.let(::bandLabel) }
        val level = cell?.let { (if (it.rat == Rat.NR && it.rsrp == null) it.csiRsrp else it.rsrp) ?: it.rssi }?.let { "${it.roundToInt()} dBm".replace('-', '−') }
        val line = listOfNotNull(title, band, level).joinToString(" · ")
        if (sims.size > 1) "${sim.sim.slot + 1}: $line" else line
    }
    return (parts + listOfNotNull(event)).filter { it.isNotEmpty() }.joinToString("  ·  ").takeIf { parts.isNotEmpty() } ?: event.orEmpty()
}

/** The cell whose level the serving panel shows: the NR leg beside an LTE anchor, else the serving one. */
private fun shownCell(sim: ResolvedSim): com.efira.app.modem.RadioCell? {
    val anchor = sim.primary?.cell ?: return null
    return (if (anchor.rat == Rat.LTE) sim.secondary.firstOrNull { it.cell.rat == Rat.NR }?.cell else null) ?: anchor
}

/** The modem event within [EVENT_BEFORE_MS] before [mark], other than marks and app lines; null if none. */
private fun eventBefore(session: ModemSession, mark: Long): String? {
    var last: com.efira.app.modem.ModemEvent? = null
    for (events in session.view(mark).events.values) {
        // In time order, so only the end is looked at.
        for (index in events.indices.reversed()) {
            val event = events[index]
            if (event.at < mark - EVENT_BEFORE_MS) break
            if (event.at > mark || event.title == ModemJournal.MARK || event.title == ModemSession.APP_TITLE) continue
            if (last == null || event.at > last.at) last = event
        }
    }
    return last?.title
}

private const val EVENT_BEFORE_MS = 10_000L

/**
 * Flags on the timeline as they come and go: a new one pops up ([appear]), a removed one fades. Driven by [update] after
 * each composition; [each] is read while drawing.
 */
@Stable
internal class FlagMotion(
    private val scope: CoroutineScope,
    flags: List<Long>,
    private val appear: AnimationSpec<Float> = spring(dampingRatio = 0.5f, stiffness = 500f),
) {
    private val shown = mutableStateMapOf<Long, Float>().apply { flags.forEach { put(it, 1f) } }
    private val moving = HashMap<Long, Job>()
    private val leaving = HashSet<Long>()
    private var known: List<Long> = flags

    fun update(flags: List<Long>) {
        if (flags == known) return
        known = flags
        val now = flags.toHashSet()
        for (time in flags) {
            val was = shown[time]
            if (was != null && time !in leaving) continue
            // New, or back while fading out.
            moving.remove(time)?.cancel()
            leaving -= time
            moving[time] = scope.launch {
                animate(was ?: 0f, 1f, animationSpec = appear) { value, _ -> shown[time] = value }
                moving -= time
            }
        }
        for (time in shown.keys.toList()) {
            if (time in now || time in leaving) continue
            moving.remove(time)?.cancel()
            leaving += time
            val from = (shown[time] ?: 1f).coerceAtMost(1f)
            moving[time] = scope.launch {
                animate(from, 0f, animationSpec = tween(180)) { value, _ -> shown[time] = value }
                shown -= time
                leaving -= time
                moving -= time
            }
        }
    }

    fun each(block: (Long, Float) -> Unit) {
        for ((time, value) in shown) block(time, value)
    }
}

@Composable
internal fun rememberFlagMotion(flags: List<Long>): FlagMotion {
    val scope = rememberCoroutineScope()
    val motion = remember { FlagMotion(scope, flags) }
    SideEffect { motion.update(flags) }
    return motion
}

/**
 * The map's mark button, over the legend, while [shown]: marks the log being recorded, live at the press, held at
 * the moment on screen; a log opened from a file is only read. Too close to another mark ([ModemSession.MARK_NEAR_MS])
 * it shakes instead. The new mark's number shows beside it for [MARK_TOLD_MS] and invokes [onMarks].
 */
@Composable
internal fun MapMarkButton(shown: Boolean, services: EfiraApp.Services, onMarks: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val shape = RoundedCornerShape(8.dp)
    val pop = remember { Animatable(1f) }
    val lit = remember { Animatable(0f) }
    val shake = remember { Animatable(1f) }
    // A new object per mark, so the same number twice (a mark taken back and put again) shows again.
    var told by remember { mutableStateOf<MarkTold?>(null) }
    val lastTold = remember { arrayOfNulls<MarkTold>(1) }
    told?.let { lastTold[0] = it }
    val pillPress = remember { MutableInteractionSource() }
    val pillHeld by pillPress.collectIsPressedAsState()
    LaunchedEffect(shown) { if (!shown) told = null }
    LaunchedEffect(told, pillHeld) {
        if (told == null || pillHeld) return@LaunchedEffect
        delay(MARK_TOLD_MS)
        told = null
    }
    fun press() {
        val cursor = services.modemPlayer.cursor.value
        val session = if (cursor == null) services.modem.session.value else cursor.session.takeIf { cursor.log == null }
        val at = cursor?.at ?: System.currentTimeMillis()
        if (session != null && services.modem.mark(session, at)) {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            val marks = session.marks()
            told = MarkTold(marks.indexOf(at).takeIf { it >= 0 }?.plus(1) ?: marks.size)
            scope.launch {
                pop.snapTo(0.7f)
                pop.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 420f))
            }
            scope.launch {
                lit.animateTo(1f, tween(120))
                delay(700)
                lit.animateTo(0f, tween(500))
            }
        } else {
            haptics.performHapticFeedback(HapticFeedbackType.Reject)
            scope.launch {
                shake.snapTo(0f)
                shake.animateTo(1f, tween(320, easing = LinearEasing))
            }
        }
    }
    AnimatedVisibility(
        shown, modifier,
        enter = fadeIn(tween(MARK_FADE_MS)) + expandVertically(tween(MARK_FADE_MS), expandFrom = Alignment.Bottom),
        exit = fadeOut(tween(MARK_FADE_MS)) + shrinkVertically(tween(MARK_FADE_MS), shrinkTowards = Alignment.Bottom),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlassBox(colors.glassControl, shape, shadow = 2.dp) {
                    Box(Modifier.size(MAP_BUTTON).pressable(::press, shape = shape, pressedScale = 0.92f), contentAlignment = Alignment.Center) {
                        AppIcon(
                            R.drawable.ic_flag,
                            Modifier.graphicsLayer {
                                scaleX = pop.value
                                scaleY = pop.value
                                // Three swings, dying out.
                                val swing = shake.value
                                translationX = if (swing < 1f) sin(swing * 3 * PI).toFloat() * (1 - swing) * SHAKE.toPx() else 0f
                            },
                            tint = lerp(colors.foreground, colors.primary, lit.value), size = 16.dp,
                            description = stringResource(R.string.modem_mark_now),
                        )
                    }
                }
                // Plain AnimatedVisibility: RowScope's own animates width every frame.
                androidx.compose.animation.AnimatedVisibility(
                    told != null,
                    enter = fadeIn(tween(160)) + slideInHorizontally(tween(220)) { -it / 3 },
                    exit = fadeOut(tween(220)),
                ) {
                    GlassBox(colors.glassControl, shape, Modifier.padding(start = 6.dp), shadow = 2.dp) {
                        Box(
                            Modifier
                                .height(MAP_BUTTON)
                                .pressable(
                                    {
                                        told = null
                                        onMarks()
                                    },
                                    shape = shape,
                                    pressedScale = 0.95f,
                                    interaction = pillPress,
                                )
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            AnimatedContent(
                                lastTold[0]?.number ?: 0,
                                transitionSpec = { fadeIn(tween(MARK_FADE_MS)) togetherWith fadeOut(tween(MARK_FADE_MS)) using SizeTransform(clip = false) },
                                label = "mark-told",
                            ) { number ->
                                Text(stringResource(R.string.modem_mark_number, number), style = AppType.xsSemibold, color = colors.foreground, maxLines = 1)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

private class MarkTold(val number: Int)

/** The map's control buttons' side (MapControls). */
private val MAP_BUTTON = 34.dp
private val SHAKE = 3.dp
private const val MARK_TOLD_MS = 3_000L

/**
 * [session]'s marks as flags on the map, each where the track draws its moment ([ModemTrack.placeAt]; none without a
 * fix near it); null [session] takes them away. They come and go as on the timeline, growing from the pole's end; a
 * tapped flag's mark goes to [onMark].
 */
@Composable
internal fun MapMarkFlags(engine: MapEngine, session: ModemSession?, revision: StateFlow<Long>, onMark: (Long) -> Unit) {
    val accent = appColors.primary.toArgb()
    LaunchedEffect(engine, accent) { engine.setMarkFlagColor(accent) }
    val scope = rememberCoroutineScope()
    // Empty at first, so the flags of a log just opened come in too. A softer spring than the timeline's: the flag is
    // larger.
    val motion = remember { FlagMotion(scope, emptyList(), spring(dampingRatio = 0.6f, stiffness = 300f)) }
    // Kept while a flag fades out.
    val places = remember { HashMap<Long, LatLon>() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(session) {
        val shown = session
        if (shown == null) {
            motion.update(emptyList())
            return@LaunchedEffect
        }
        // A recording's marks change as it goes, and the fix that places a mark may come just after it.
        revision.flowWithLifecycle(lifecycle).conflate().collect {
            val placed = shown.marks().filter { mark ->
                val place = ModemTrack.placeAt(shown.placesUpTo(mark + ModemTrack.SAMPLE_REACH_MS), mark)
                if (place != null) places[mark] = place
                place != null
            }
            motion.update(placed)
        }
    }
    LaunchedEffect(engine) {
        snapshotFlow { flagsJson(motion, places) }.collect(engine::setMarkFlags)
    }
    val go by rememberUpdatedState(onMark)
    DisposableEffect(engine) {
        engine.onMarkFlagClick = { go(it) }
        onDispose {
            engine.onMarkFlagClick = null
            engine.setMarkFlags(MapEngine.EMPTY)
        }
    }
}

/** The flags [motion] shows as GeoJSON: `t` the mark, `a` opacity, `s` size (from [FLAG_SMALLEST], past 1 as it pops). */
private fun flagsJson(motion: FlagMotion, places: Map<Long, LatLon>): String {
    val features = StringBuilder()
    motion.each { time, shown ->
        val place = places[time] ?: return@each
        if (shown <= 0f) return@each
        if (features.isNotEmpty()) features.append(',')
        features.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""").append(place.lon).append(',').append(place.lat)
        features.append("""]},"properties":{"t":""").append(time)
        features.append(""","a":""").append(hundredths(shown.coerceAtMost(1f)))
        features.append(""","s":""").append(hundredths(FLAG_SMALLEST + (1 - FLAG_SMALLEST) * shown)).append("}}")
    }
    return if (features.isEmpty()) MapEngine.EMPTY else """{"type":"FeatureCollection","features":[$features]}"""
}

/** Rounded, so a flag coming to rest stops sending the map new data. */
private fun hundredths(value: Float): Double = (value * 100).roundToInt() / 100.0

/** A map flag's size as it comes in. */
private const val FLAG_SMALLEST = 0.7f
