package com.efira.app.ui.modem

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.Dp
import java.util.Calendar
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.log.AnonymousLog
import com.efira.app.modem.log.Cursor
import com.efira.app.modem.log.LogCut
import com.efira.app.modem.log.LogSweep
import com.efira.app.modem.log.LogFormat
import com.efira.app.modem.log.OpenedLog
import com.efira.app.modem.log.LogStore
import com.efira.app.modem.log.ModemPlayer
import com.efira.app.modem.log.ModemSession
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.pressable
import com.efira.app.ui.glass.LocalGlass
import com.efira.app.ui.glass.glass
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.CardNote
import com.efira.app.ui.settings.SwitchRow
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import java.io.File
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ln

/** Replay speed multipliers, cycled in order. */
private val SPEEDS = listOf(1, 2, 5, 10, 30)

/** What the bar's first line shows: the moment, the part picked to keep, or a part just saved. */
private enum class TopLine { PLAY, TRIM, SAVED }

/**
 * Draws no glass of its own; it sits on StashedPopup's. Marks ([ModemSession.marks]) stand on the timeline as flags,
 * stepped through and listed by the chip after the clock. With [ModemPlayer.trim] the bar picks a part of the log to
 * keep ([CutSheet]).
 */
@Composable
internal fun ReplayBar(cursor: Cursor, revision: Long, player: ModemPlayer, services: EfiraApp.Services, logName: Boolean = false) {
    val colors = appColors
    val session = cursor.session
    val live = cursor.log == null
    val start = session.firstReadingAt ?: session.firstAt
    // A live session keeps growing while held, so its end moves with every reading.
    val end = remember(session, revision) { maxOf(session.lastReadingAt ?: session.lastAt, start + 1) }
    // Marks have flags of their own.
    val marks = remember(session, revision) { session.allEvents().mapNotNull { event -> event.at.takeIf { event.title != ModemJournal.MARK } } }
    val flags = remember(session, revision) { session.marks() }
    val part by player.trim.collectAsStateWithLifecycle()
    // Slow-drag level: each step the finger is raised above the timeline halves the drag (0 = on it).
    var slow by remember { mutableIntStateOf(0) }
    // The part's end being dragged: 0 its start, 1 its end, −1 none.
    var handle by remember { mutableIntStateOf(-1) }
    var listing by remember { mutableStateOf(false) }
    var cutting by remember { mutableStateOf<CutRequest?>(null) }
    var saved by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(saved) {
        if (saved == null) return@LaunchedEffect
        delay(SAVED_SHOWN_MS)
        saved = null
    }
    // Kept for the way out of the trim line.
    val lastPart = remember { arrayOfNulls<LongRange>(1) }
    part?.let { lastPart[0] = it }
    val lastSaved = remember { arrayOfNulls<String>(1) }
    saved?.let { lastSaved[0] = it }
    // Back leaves the part being picked before the log.
    androidx.activity.compose.BackHandler(part != null) { player.endTrim() }
    // The chunks' sizes, read once per trim, for the part's expected size.
    val chunks by produceState<OpenedLog?>(null, session, part != null) {
        value = if (part == null) null else withContext(Dispatchers.IO) { LogCut.chunksOf(cursor.log ?: session.file) }
    }
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp, top = 6.dp, bottom = 6.dp)) {
        val line = when {
            saved != null -> TopLine.SAVED
            part != null -> TopLine.TRIM
            else -> TopLine.PLAY
        }
        AnimatedContent(
            line, Modifier.padding(end = 4.dp),
            transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) using SizeTransform(clip = false) },
            contentAlignment = Alignment.CenterStart,
            label = "replay-line",
        ) { shown ->
            Row(Modifier.fillMaxWidth().heightIn(min = TOP_LINE), verticalAlignment = Alignment.CenterVertically) {
                when (shown) {
                    TopLine.PLAY -> {
                        Text(replayClock(cursor.at), style = AppType.number.copy(fontWeight = FontWeight(600)), color = colors.foreground)
                        AnimatedVisibility(
                            flags.isNotEmpty() || live,
                            Modifier.offset(y = -DIGITS_RISE),
                            enter = fadeIn(tween(FOLD_MS)) + androidx.compose.animation.expandHorizontally(tween(FOLD_MS, easing = FoldEase), expandFrom = Alignment.Start),
                            exit = fadeOut(tween(150)) + androidx.compose.animation.shrinkHorizontally(tween(FOLD_MS, easing = FoldEase), shrinkTowards = Alignment.Start),
                        ) {
                            MarksChip(
                                flags, cursor.at, Modifier.padding(start = 8.dp), onGo = player::seek, onList = { listing = true },
                                onAdd = if (live) ({ services.modem.mark(session, cursor.at) }) else null,
                            )
                        }
                        val name = cursor.log?.nameWithoutExtension?.takeIf { logName }
                        if (name != null) {
                            Text(
                                name, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(start = 8.dp, end = 8.dp),
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        val right = if (slow > 0) {
                            stringResource(R.string.modem_replay_slow, slowRate(slow))
                        } else if (live) {
                            val behind = end - cursor.at
                            if (behind < 1_000) stringResource(R.string.modem_live) else stringResource(R.string.modem_replay_behind, duration(behind))
                        } else {
                            duration(cursor.at - start) + " / " + duration(end - start)
                        }
                        Text(right, style = AppType.xs, color = if (slow > 0) colors.primary else colors.mutedForeground, maxLines = 1)
                        Box(
                            Modifier.padding(start = 4.dp).size(width = 32.dp, height = TOP_LINE)
                                .pressable({ player.startTrim() }, shape = CircleShape, pressedScale = 0.9f),
                            contentAlignment = Alignment.Center,
                        ) { AppIcon(R.drawable.ic_scissors, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.modem_trim)) }
                    }
                    TopLine.TRIM -> {
                        val shownPart = part ?: lastPart[0] ?: (start..end)
                        TrimEnds(shownPart, handle)
                        Spacer(Modifier.weight(1f))
                        val size = remember(chunks, shownPart) {
                            chunks?.let { LogCut.estimate(it, shownPart.first, shownPart.last, until = session.lastAt.takeIf { live }) }
                        }
                        val about = listOfNotNull(
                            if (slow > 0) stringResource(R.string.modem_replay_slow, slowRate(slow)) else duration(shownPart.last - shownPart.first),
                            size?.let { stringResource(R.string.modem_trim_size, sizeText(it.records + it.diag)) },
                        ).joinToString(" · ")
                        Text(about, style = AppType.xs, color = if (slow > 0) colors.primary else colors.mutedForeground, maxLines = 1)
                    }
                    TopLine.SAVED -> {
                        AppIcon(R.drawable.ic_check, tint = colors.emerald, size = 16.dp)
                        Text(
                            stringResource(R.string.modem_trim_saved, saved ?: lastSaved[0].orEmpty()), style = AppType.xsSemibold, color = colors.emerald,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 6.dp),
                        )
                    }
                }
            }
        }
        TimelineSlider(
            start = start,
            end = end,
            at = cursor.at,
            marks = marks,
            flags = flags,
            part = part,
            onSeek = player::seek,
            onScrub = player::scrub,
            onSlow = { slow = it },
            onPart = player::setTrim,
            onHandle = { handle = it },
            modifier = Modifier.padding(end = 4.dp, top = 8.dp, bottom = 2.dp),
        )
        AnimatedContent(
            part != null,
            transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) using SizeTransform(clip = false) },
            contentAlignment = Alignment.CenterStart,
            label = "replay-buttons",
        ) { trimming ->
            if (trimming) {
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppButton(stringResource(R.string.modem_log_cancel), { player.endTrim() }, kind = ButtonKind.GHOST, icon = R.drawable.ic_close, height = 36.dp)
                    Spacer(Modifier.weight(1f))
                    val shownPart = part ?: lastPart[0]
                    val any = shownPart != null && session.readingsIn(shownPart.first, shownPart.last) > 0
                    AppButton(
                        stringResource(R.string.modem_trim_save),
                        { part?.let { cutting = CutRequest(session, cursor.log ?: session.file, live, it.first, it.last) } },
                        icon = R.drawable.ic_scissors, enabled = any, height = 36.dp, iconGap = 8.dp, contentPadding = PaddingValues(horizontal = 14.dp),
                    )
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // The transport buttons split what the speed chip and the close button leave, each up to TRANSPORT_WIDTH,
                    // so narrow screens shrink them instead of pushing the close button out.
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        val wide = Modifier.weight(1f, fill = false).widthIn(min = 44.dp, max = TRANSPORT_WIDTH).fillMaxWidth()
                        RoundButton(R.drawable.ic_previous, stringResource(R.string.modem_replay_back), wide, repeat = true) { player.step(-1) }
                        RoundButton(
                            if (cursor.playing) R.drawable.ic_pause else R.drawable.ic_play,
                            stringResource(if (cursor.playing) R.string.modem_replay_pause else R.string.modem_replay_play),
                            wide,
                            filled = true,
                        ) { player.toggle() }
                        RoundButton(R.drawable.ic_next, stringResource(R.string.modem_replay_forward), wide, repeat = true) { player.step(1) }
                        // The click takes the speed, not the cursor: a stale accessibility snapshot keeps old click handlers,
                        // and the cursor holds the whole session.
                        val speed = cursor.speed
                        Box(
                            Modifier
                                .padding(start = 4.dp)
                                .height(30.dp)
                                .background(colors.foreground.copy(alpha = 0.06f), CircleShape)
                                .pressable({ player.setSpeed(SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]) }, shape = CircleShape, pressedScale = 0.95f)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) { Text("$speed×", style = AppType.xsSemibold, color = colors.foreground) }
                    }
                    AppButton(
                        stringResource(if (live) R.string.modem_live else R.string.modem_log_close),
                        { player.release() },
                        kind = ButtonKind.GHOST,
                        icon = if (live) null else R.drawable.ic_close,
                        height = 36.dp,
                        trailingIcon = if (live) R.drawable.ic_arrow_right_double else null,
                        trailingTint = colors.mutedForeground,
                    )
                }
            }
        }
    }
    MarksSheet(listing, session, cursor.at, live, services, onDismiss = { listing = false })
    CutSheet(cutting, services, onDismiss = { cutting = null }) { name ->
        cutting = null
        player.endTrim()
        saved = name
    }
}

/** The part's two ends as clock times, the one being dragged ([handle]) in the accent colour. */
@Composable
private fun TrimEnds(part: LongRange, handle: Int) {
    val colors = appColors
    val first by androidx.compose.animation.animateColorAsState(if (handle == 0) colors.primary else colors.foreground, tween(FOLD_MS), label = "trim-first")
    val last by androidx.compose.animation.animateColorAsState(if (handle == 1) colors.primary else colors.foreground, tween(FOLD_MS), label = "trim-last")
    val style = AppType.number.copy(fontWeight = FontWeight(600))
    Text(replayClock(part.first), style = style, color = first)
    Text(" – ", style = style, color = colors.mutedForeground)
    Text(replayClock(part.last), style = style, color = last)
}

/**
 * With [repeat], holding the button repeats the click after [REPEAT_AFTER_MS], speeding up to [REPEAT_FASTEST_MS]; the
 * release after such a run adds no click of its own.
 */
@Composable
private fun RoundButton(icon: Int, description: String, modifier: Modifier, filled: Boolean = false, repeat: Boolean = false, onClick: () -> Unit) {
    val colors = appColors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val action by rememberUpdatedState(onClick)
    var repeated by remember { mutableStateOf(false) }
    if (repeat) {
        LaunchedEffect(pressed) {
            if (!pressed) return@LaunchedEffect
            repeated = false
            delay(REPEAT_AFTER_MS)
            var gap = REPEAT_FIRST_MS
            while (true) {
                repeated = true
                action()
                delay(gap)
                gap = maxOf(REPEAT_FASTEST_MS, gap * 85 / 100)
            }
        }
    }
    Box(
        modifier
            .height(44.dp)
            .padding(4.dp)
            .background(if (filled) colors.primary else Color.Transparent, CircleShape)
            .pressable({ if (repeated) repeated = false else onClick() }, shape = CircleShape, pressedScale = 0.94f, interaction = interaction),
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(icon, animationSpec = tween(150), label = "replay-icon") {
            AppIcon(it, tint = if (filled) colors.onPrimary else colors.foreground, size = 20.dp, description = description)
        }
    }
}

/**
 * Events ([marks]) are binned into a column every [MARK_COLUMN]: a long log has thousands, and one mark per event
 * merges into a solid bar. [flags] stand above the track; a touch or a drag on the track within [FLAG_PULL] of one lands
 * on it. Raising the finger while dragging slows the drag ([onSlow]: halved every [SLOW_STEP], down to 1/2^[SLOWEST]);
 * each new speed continues from the current moment, so the thumb leaves the finger. With a [part] the touch takes the
 * part's nearer end instead ([onHandle]: 0 start, 1 end, −1 let go), moves it ([onPart]) and the cursor with it.
 */
@Composable
private fun TimelineSlider(
    start: Long,
    end: Long,
    at: Long,
    marks: List<Long>,
    flags: List<Long>,
    part: LongRange?,
    onSeek: (Long) -> Unit,
    onScrub: (Boolean) -> Unit,
    onSlow: (Int) -> Unit,
    onPart: (Long, Long) -> Unit,
    onHandle: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = appColors
    val seek by rememberUpdatedState(onSeek)
    val scrub by rememberUpdatedState(onScrub)
    val slowed by rememberUpdatedState(onSlow)
    val parted by rememberUpdatedState(onPart)
    val handled by rememberUpdatedState(onHandle)
    val span by rememberUpdatedState(start to end)
    val flagged by rememberUpdatedState(flags)
    val picked by rememberUpdatedState(part)
    val haptics = LocalHapticFeedback.current
    // Claim the drag so the bar's swipe doesn't take it.
    val own = LocalOwnDrags.current
    // Which end of the part is held, for its grip to grow.
    var holding by remember { mutableIntStateOf(-1) }
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .height(32.dp)
            .pointerInput(own) {
                val thumb = THUMB.toPx() / 2
                val width = (size.width - 2 * thumb).coerceAtLeast(1f)
                val onTrack = SLOW_FROM.toPx()
                val step = SLOW_STEP.toPx()
                val pull = FLAG_PULL.toPx()
                fun levelAt(y: Float): Int {
                    val raised = size.height / 2f - y - onTrack
                    return if (raised <= 0f) 0 else minOf(SLOWEST, 1 + (raised / step).toInt())
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    own.taken = true
                    scrub(true)
                    var (from, to) = span
                    fun timeAt(x: Float): Long = from + ((to - from) * ((x - thumb) / width).coerceIn(0f, 1f).toDouble()).toLong()
                    fun xOf(time: Long): Float = thumb + width * ((time - from).toDouble() / (to - from).coerceAtLeast(1)).toFloat()
                    val held = picked?.let { now -> if (kotlin.math.abs(down.position.x - xOf(now.first)) <= kotlin.math.abs(down.position.x - xOf(now.last))) 0 else 1 } ?: -1
                    holding = held
                    if (held >= 0) handled(held)
                    var snapped: Long? = null
                    // Within FLAG_PULL of a flag, on the track: the flag's moment.
                    fun landed(time: Long, level: Int): Long {
                        val x = xOf(time)
                        val flag = if (level > 0) null else flagged.minByOrNull { kotlin.math.abs(xOf(it) - x) }?.takeIf { kotlin.math.abs(xOf(it) - x) <= pull }
                        if (flag != snapped) {
                            snapped = flag
                            if (flag != null) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        }
                        return flag ?: time
                    }
                    fun put(time: Long) {
                        val now = picked
                        if (held < 0 || now == null) {
                            seek(time)
                            return
                        }
                        val first = if (held == 0) time.coerceIn(from, maxOf(from, now.last - SHORTEST_PART_MS)) else now.first
                        val last = if (held == 1) time.coerceIn(minOf(to, now.first + SHORTEST_PART_MS), to) else now.last
                        parted(first, last)
                        seek(if (held == 0) first else last)
                    }
                    var level = 0
                    var anchorX = down.position.x
                    var anchorAt = timeAt(down.position.x)
                    var moment = landed(anchorAt, 0)
                    try {
                        put(moment)
                        drag(down.id) { pointer ->
                            pointer.consume()
                            span.let { from = it.first; to = it.second }
                            val now = levelAt(pointer.position.y)
                            if (now != level) {
                                // Re-anchor so the new speed continues from the current moment.
                                level = now
                                anchorX = pointer.position.x
                                anchorAt = moment
                                slowed(level)
                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            }
                            val moved = (pointer.position.x - anchorX) / width * (to - from).toDouble() / (1 shl level)
                            moment = landed((anchorAt + moved.toLong()).coerceIn(from, to), level)
                            put(moment)
                        }
                    } finally {
                        own.taken = false
                        holding = -1
                        slowed(0)
                        scrub(false)
                        if (held >= 0) handled(-1)
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val thumb = THUMB
        val track = maxWidth - thumb
        val columns = (track / MARK_COLUMN).toInt().coerceAtLeast(1)
        val counts = remember(marks, start, end, columns) { markColumns(marks, start, end, columns) }
        // The part's look comes and goes; its last ends are kept for the way out.
        val trimmed by animateFloatAsState(if (part != null) 1f else 0f, tween(TRIM_MS, easing = FoldEase), label = "trim")
        val lastPart = remember { arrayOfNulls<LongRange>(1) }
        part?.let { lastPart[0] = it }
        val firstGrip by animateFloatAsState(if (holding == 0) 1f else 0f, tween(FOLD_MS), label = "trim-grip-first")
        val lastGrip by animateFloatAsState(if (holding == 1) 1f else 0f, tween(FOLD_MS), label = "trim-grip-last")
        val motion = rememberFlagMotion(flags)
        val mark = colors.foreground
        val accent = colors.primary
        val ground = colors.background
        val line = colors.border
        val grip = colors.onPrimary
        Canvas(Modifier.fillMaxWidth().height(32.dp)) {
            val left = thumb.toPx() / 2
            val width = size.width - 2 * left
            val middle = size.height / 2
            val span = (end - start).coerceAtLeast(1).toDouble()
            fun xOf(time: Long): Float = left + width * ((time - start) / span).toFloat().coerceIn(0f, 1f)
            // Events.
            val most = counts.max()
            if (most > 0) {
                // Log scale: a single event still shows next to a column of hundreds, which still stands out.
                val scale = ln(1f + most)
                val step = width / columns
                val tall = MARK_HEIGHT.toPx()
                val stroke = 1.dp.toPx()
                for (i in counts.indices) {
                    if (counts[i] == 0) continue
                    val weight = ln(1f + counts[i]) / scale
                    val height = tall * (MARK_SHORTEST + (1 - MARK_SHORTEST) * weight)
                    val x = left + step * (i + 0.5f)
                    drawLine(mark.copy(alpha = 0.18f + 0.22f * weight), Offset(x, middle - height / 2), Offset(x, middle + height / 2), stroke)
                }
            }
            // Track, and what has been played or the part picked.
            val thick = 4.dp.toPx()
            drawLine(line, Offset(left, middle), Offset(left + width, middle), thick, StrokeCap.Round)
            val cursorX = xOf(at)
            if (trimmed < 1f) drawLine(accent.copy(alpha = accent.alpha * (1f - trimmed)), Offset(left, middle), Offset(cursorX, middle), thick, StrokeCap.Round)
            val shownPart = part ?: lastPart[0]
            val firstX = shownPart?.let { xOf(it.first) } ?: left
            val lastX = shownPart?.let { xOf(it.last) } ?: (left + width)
            if (trimmed > 0f) drawLine(accent.copy(alpha = accent.alpha * trimmed), Offset(firstX, middle), Offset(lastX, middle), thick, StrokeCap.Round)
            // Flags: a pole up from the track and a pennant above the thumb.
            val pole = 1.5.dp.toPx()
            val top = 1.dp.toPx()
            val pennant = PENNANT_WIDTH.toPx()
            val pennantTall = PENNANT_HEIGHT.toPx()
            motion.each { time, shown ->
                if (shown <= 0f) return@each
                val x = xOf(time)
                val ink = accent.copy(alpha = accent.alpha * shown.coerceAtMost(1f))
                drawLine(ink, Offset(x, middle), Offset(x, top), pole)
                val flag = Path().apply {
                    moveTo(x, top)
                    lineTo(x + pennant * shown, top + pennantTall / 2)
                    lineTo(x, top + pennantTall)
                    close()
                }
                drawPath(flag, ink)
            }
            if (trimmed > 0f) {
                // Outside the part: veiled.
                val veil = ground.copy(alpha = 0.62f * trimmed)
                if (firstX > 0f) drawRect(veil, Offset(0f, 0f), androidx.compose.ui.geometry.Size(firstX, size.height))
                if (lastX < size.width) drawRect(veil, Offset(lastX, 0f), androidx.compose.ui.geometry.Size(size.width - lastX, size.height))
            }
            if (trimmed < 1f) {
                // The thumb, out of the way while a part is picked: its end moves the cursor.
                val shown = 1f - trimmed
                val radius = thumb.toPx() / 2
                drawCircle(Color.Black.copy(alpha = 0.16f * shown), radius + 1.dp.toPx(), Offset(cursorX, middle + 0.5.dp.toPx()))
                drawCircle(Color.White.copy(alpha = shown), radius, Offset(cursorX, middle))
                drawCircle(accent.copy(alpha = accent.alpha * shown), radius - 0.75.dp.toPx(), Offset(cursorX, middle), style = Stroke(1.5.dp.toPx()))
            }
            if (trimmed > 0f) {
                // The part's frame: its two ends as grips joined above and below.
                val ink = accent.copy(alpha = accent.alpha * trimmed)
                val edge = 1.5.dp.toPx()
                val frameTop = 3.dp.toPx()
                val frameBottom = size.height - 3.dp.toPx()
                drawLine(ink, Offset(firstX, frameTop), Offset(lastX, frameTop), edge)
                drawLine(ink, Offset(firstX, frameBottom), Offset(lastX, frameBottom), edge)
                for ((x, held) in listOf(firstX to firstGrip, lastX to lastGrip)) {
                    val wide = (GRIP_WIDTH + (GRIP_HELD - GRIP_WIDTH) * held).toPx()
                    drawRoundRect(
                        ink, Offset(x - wide / 2, frameTop - edge / 2), androidx.compose.ui.geometry.Size(wide, frameBottom - frameTop + edge),
                        androidx.compose.ui.geometry.CornerRadius(wide / 2),
                    )
                    val notch = 5.dp.toPx()
                    drawLine(grip.copy(alpha = trimmed), Offset(x, middle - notch), Offset(x, middle + notch), 1.5.dp.toPx(), StrokeCap.Round)
                }
            }
        }
    }
}

/** Event marks: a column every [MARK_COLUMN], up to [MARK_HEIGHT] tall; a single event gets [MARK_SHORTEST] of it. */
private val MARK_COLUMN = 2.dp
private val MARK_HEIGHT = 16.dp
private const val MARK_SHORTEST = 0.5f

private val THUMB = 16.dp

/** A flag's pennant, at the top of the timeline, above the thumb. */
private val PENNANT_WIDTH = 7.dp
private val PENNANT_HEIGHT = 6.dp

/** A touch this close to a flag lands on it. */
private val FLAG_PULL = 10.dp

/** The part's grips, and while one is held. */
private val GRIP_WIDTH = 8.dp
private val GRIP_HELD = 11.dp

/** A part is at least this long. */
private const val SHORTEST_PART_MS = 1_000L

private const val TRIM_MS = 220

/** Height of the bar's first line, the same whatever it shows. */
private val TOP_LINE = 28.dp

/** How far the clock's digits stand above the middle of their line, by the font's metrics: the chip is centred on them. */
private val DIGITS_RISE = 0.4.dp

/** How long «Saved as…» stays. */
private const val SAVED_SHOWN_MS = 3_500L

/** Counts [marks] in each of [columns] equal parts of [start]..[end]; marks outside are ignored. */
private fun markColumns(marks: List<Long>, start: Long, end: Long, columns: Int): IntArray {
    val counts = IntArray(columns)
    val span = (end - start).toDouble()
    for (at in marks) {
        if (at < start || at > end) continue
        counts[minOf(columns - 1, ((at - start) / span * columns).toInt())]++
    }
    return counts
}

/** Below this the finger is on the timeline; every [SLOW_STEP] higher halves the drag, at most [SLOWEST] times. */
private val SLOW_FROM = 36.dp
private val SLOW_STEP = 44.dp
private const val SLOWEST = 6

private fun slowRate(level: Int): String = when (level) {
    1 -> "½"
    2 -> "¼"
    3 -> "⅛"
    else -> "1/${1 shl level}"
}

/**
 * Log opening progress; the log is read a few minutes at a time, so the bar is animated between steps. [raw]: a raw
 * modem log is first made a log — its own step, the words and the bar cross-fading to the opening's after it. [onStop]:
 * a button at the end stops it.
 */
@Composable
internal fun LoadingBar(progress: Float, modifier: Modifier = Modifier, raw: Boolean = false, onStop: (() -> Unit)? = null) {
    val colors = appColors
    Row(
        modifier.fillMaxWidth().glass(LocalGlass.current, RoundedCornerShape(18.dp), colors.glassControl).padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Crossfade(raw, Modifier.weight(1f).padding(vertical = 12.dp), animationSpec = tween(220), label = "log step") { making ->
            // The step faded out keeps where it ended: a raw log made is whole.
            val value = if (making == raw) progress else if (making) 1f else 0f
            val shown by animateFloatAsState(value, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow), label = "log read")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (making) R.string.modem_log_making else R.string.modem_log_loading, (shown * 100).toInt()), style = AppType.xs, color = colors.mutedForeground)
                Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(colors.border)) {
                    Box(Modifier.fillMaxWidth(shown.coerceIn(0.02f, 1f)).height(4.dp).background(colors.primary))
                }
            }
        }
        if (onStop != null) {
            Box(Modifier.padding(start = 6.dp).size(36.dp).pressable(onStop, shape = CircleShape), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.modem_log_stop_loading))
            }
        } else {
            Spacer(Modifier.width(8.dp))
        }
    }
}

/** Fold state of the groups and folders is persisted in [LogStore]. */
@Composable
internal fun LogsSheet(visible: Boolean, onDismiss: () -> Unit, services: EfiraApp.Services) {
    val colors = appColors
    val context = LocalContext.current
    val modem = services.modem
    val store = modem.logs
    val live by modem.session.collectAsStateWithLifecycle()
    // Read only inside the open sheet, so a closed sheet isn't recomposed on every reading.
    val revision = modem.revision.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    // Null until first read; a momentary empty list would make every log fade in.
    var listing by remember { mutableStateOf<LogStore.Listing?>(null) }
    var othersHidden by remember { mutableStateOf(false) }
    // Pre-read once shortly after start: the first listing opens every log's header and is slow, so the sheet would
    // otherwise open before its list.
    LaunchedEffect(Unit) {
        delay(WARM_MS)
        if (listing != null) return@LaunchedEffect
        val (read, hidden) = withContext(Dispatchers.IO) { runCatching { store.listing() }.getOrNull() to store.othersHidden() }
        if (listing == null) {
            listing = read
            othersHidden = hidden
        }
    }
    // Re-read on opening, after a change, and as the live log grows (every few seconds).
    LaunchedEffect(visible, refresh) {
        if (!visible) return@LaunchedEffect
        // Only with the first list, as the check writes to the storage; both change at once, so the sheet resizes once.
        var check = true
        snapshotFlow { revision.value / 10 }.collectLatest {
            val (read, hidden) = withContext(Dispatchers.IO) { runCatching { store.listing() }.getOrNull() to (if (check) store.othersHidden() else othersHidden) }
            listing = read ?: listing ?: LogStore.Listing(emptyList(), emptyList())
            othersHidden = hidden
            check = false
        }
    }
    val entries = listing?.entries.orEmpty()
    val folders = listing?.folders.orEmpty()
    // Pre-read the raw export format of logs with raw diagnostics, so their actions sheet has it when it opens.
    LaunchedEffect(listing) {
        val unread = listing?.entries?.filter { it.diag && !store.diagRead(it) }.orEmpty()
        if (unread.isNotEmpty()) withContext(Dispatchers.IO) { for (entry in unread) runCatching { store.diagExtension(entry) } }
    }
    var shut by remember { mutableStateOf(store.shutGroups) }
    var opened by remember { mutableStateOf(store.openFolders) }
    fun flipGroup(group: String) {
        shut = if (group in shut) shut - group else shut + group
        store.shutGroups = shut
    }
    fun openFolder(folder: String, open: Boolean) {
        val key = folder.lowercase()
        opened = if (open) opened + key else opened - key
        store.openFolders = opened
    }
    // The order picked last; a log's search, cleared once the sheet has gone.
    var sort by remember { mutableStateOf(LogSort.of(store.sortBy)) }
    var descending by remember { mutableStateOf(store.sortDescending ?: sort.firstDescending) }
    fun sortBy(by: LogSort) {
        if (by == sort) descending = !descending else {
            sort = by
            descending = by.firstDescending
        }
        store.sortBy = sort.name
        store.sortDescending = descending
    }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var focusAsked by remember { mutableStateOf(false) }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    fun flipSearch() {
        searching = !searching
        focusAsked = searching
        if (!searching) {
            query = ""
            focus.clearFocus()
        }
    }
    LaunchedEffect(visible) {
        if (visible) return@LaunchedEffect
        // After the sheet's way out, so its list does not change while it leaves.
        delay(SEARCH_KEPT_MS)
        searching = false
        query = ""
    }
    var acting by remember { mutableStateOf<LogStore.Entry?>(null) }
    var naming by remember { mutableStateOf<Naming?>(null) }
    var copying by remember { mutableStateOf<Copying?>(null) }
    var moving by remember { mutableStateOf<LogStore.Entry?>(null) }
    var folderActing by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<FolderEdit?>(null) }
    // The folder new logs are recorded into; re-read with the list.
    val recordFolder = remember(listing) { store.recordFolder }
    var linking by remember { mutableStateOf<com.efira.app.links.MlogOutgoing?>(null) } // a link on efira.app

    val scope = rememberCoroutineScope()
    fun failed(failure: Exception) {
        val said = if (failure is LogStore.FolderTaken) context.getString(R.string.modem_log_folder_taken, failure.name) else failure.message ?: failure.javaClass.simpleName
        Toast.makeText(context, if (failure is LogStore.FolderTaken) said else context.getString(R.string.modem_log_failed, said), Toast.LENGTH_LONG).show()
    }

    fun openFailed(failure: Exception) {
        Toast.makeText(context, logFailure(context, failure), Toast.LENGTH_LONG).show()
    }

    /** Runs [work] off the main thread (SAF copies and renames are slow), reports failures and re-reads the list. */
    fun change(work: () -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { work() }
            } catch (failure: Exception) {
                failed(failure)
            }
            refresh++
        }
    }

    /**
     * Opens the file [readable] returns (run off the main thread, as it may copy), picking a part of it with [trim];
     * [taken] runs once it is ready.
     */
    fun play(taken: () -> Unit = {}, trim: Boolean = false, readable: () -> File) {
        scope.launch {
            val file = try {
                withContext(Dispatchers.IO) { readable() }
            } catch (failure: Exception) {
                openFailed(failure)
                return@launch
            }
            taken()
            services.modemPlayer.open(file, ::openFailed, trim)
        }
    }

    /** Opens [entry], with [trim] picking a part of it; the log being recorded is held instead. */
    fun open(entry: LogStore.Entry, trim: Boolean = false) {
        onDismiss()
        val session = live
        if (session != null && entry.key == session.file.path) {
            services.modemPlayer.hold()
            if (trim) services.modemPlayer.startTrim()
            return
        }
        // A log in the chosen folder is read from a copy on the app's storage.
        play(trim = trim) { store.readable(entry, keep = services.modemPlayer.cursor.value?.log) }
    }

    /** Moves [entry] into [folder] (null: out of any folder). */
    fun move(entry: LogStore.Entry, folder: String?) {
        if (folder != null) openFolder(folder, true)
        change { store.moveTo(entry, folder) }
    }

    // The format is detected from the first bytes. A log of the app's: the sheet stays open until it is taken, so another
    // can be picked. Raw modem logs (one log's files picked together: a .sdmraw with its .idx, a .log.gz, a .gpx with
    // them): the sheet closes, and the bar under the page shows them being made a log, with a button to stop.
    val pickLog = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val ours = uris.size == 1 && withContext(Dispatchers.IO) { store.isLog(uris[0]) }
            if (ours) {
                play(taken = onDismiss) { store.imported(uris, keep = services.modemPlayer.cursor.value?.log) }
            } else {
                onDismiss()
                services.modemPlayer.openImported(::openFailed) { reading ->
                    store.imported(uris, keep = services.modemPlayer.cursor.value?.log, reading = reading)
                }
            }
        }
    }

    val pickFolder = rememberLogFolderPicker(store, ::failed) { refresh++ }
    val reachOthers = rememberOthersAccess(store, ::failed) { refresh++ }

    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.modem_logs_title), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.weight(1f))
            Box(
                Modifier.padding(end = 8.dp).size(34.dp).background(colors.background, HeaderShape).border(1.dp, colors.border, HeaderShape)
                    .pressable({ editing = FolderEdit.New() }, shape = HeaderShape),
                contentAlignment = Alignment.Center,
            ) { AppIcon(R.drawable.ic_folder_add, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.modem_log_folder_new)) }
            // Any MIME type: logs sent through messengers often lose theirs.
            AppButton(
                stringResource(R.string.modem_log_open_file), { pickLog.launch(arrayOf("*/*")) },
                kind = ButtonKind.OUTLINE, icon = R.drawable.ic_folder, height = 34.dp, iconGap = 8.dp, contentPadding = PaddingValues(horizontal = 12.dp),
            )
        }
        Hairline(colors.border)
        val session = live
        val reading by modem.recording.collectAsStateWithLifecycle()
        // Dropped with the log it asks about and with the sheet.
        var discarding by remember(session, visible) { mutableStateOf(false) }
        // The last log written, for the row under it while that row folds away; not state, as it is set while composing.
        val lastLog = remember { arrayOfNulls<ModemSession>(1) }.also { if (session != null) it[0] = session }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.modem_log_current), style = AppType.xs, color = colors.mutedForeground)
            // Keyed by the session itself: a new log fades in, a save (a new file name) does not. All three states take
            // [LIVE_ROW]: the list under it grows with a lag (animateContentSize), so a change in height would move the
            // whole sheet.
            AnimatedContent(
                session to (discarding && session != null),
                transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) using SizeTransform(clip = false) },
                contentAlignment = Alignment.CenterStart,
                label = "live-log",
            ) { (log, asking) ->
                Box(Modifier.fillMaxWidth().heightIn(min = LIVE_ROW), contentAlignment = Alignment.CenterStart) {
                    when {
                        // Between an ended log and the reading that starts the next one.
                        log == null -> Text(stringResource(if (reading) R.string.modem_log_current_next else R.string.modem_log_current_none), style = AppType.sm, color = colors.foreground)
                        asking -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.modem_log_discard_confirm), style = AppType.sm, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            AppButton(stringResource(R.string.modem_log_cancel), { discarding = false }, kind = ButtonKind.OUTLINE, height = 36.dp, contentPadding = PaddingValues(horizontal = 12.dp))
                            AppButton(
                                stringResource(R.string.modem_log_discard),
                                { modem.discardLog(log)?.let { ending -> scope.launch { ending.join(); refresh++ } } ?: run { discarding = false } },
                                icon = R.drawable.ic_delete, height = 36.dp, iconGap = 6.dp, contentPadding = PaddingValues(horizontal = 12.dp),
                            )
                        }
                        else -> {
                            val entry = entries.firstOrNull { it.key == log.file.path }
                            val saved = entry?.saved == true || store.isSaved(log.file)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(log.file.nameWithoutExtension, style = AppType.smMedium, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(liveMeta(log, revision.value), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                // Ends the log and deletes it; the next reading starts a new one (ModemMonitor.discardLog).
                                Box(
                                    Modifier.size(36.dp).background(colors.background, HeaderShape).border(1.dp, colors.border, HeaderShape)
                                        .pressable({ discarding = true }, shape = HeaderShape),
                                    contentAlignment = Alignment.Center,
                                ) { AppIcon(R.drawable.ic_delete, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.modem_log_discard)) }
                                val folder = if (saved) entry?.folder ?: store.folderOf(log.file) else null
                                AnimatedContent(
                                    saved to folder,
                                    transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) using SizeTransform(clip = false) },
                                    contentAlignment = Alignment.CenterEnd,
                                    label = "live-saved",
                                ) { (isSaved, into) ->
                                    if (isSaved) {
                                        Text(
                                            if (into == null) stringResource(R.string.modem_log_saved) else stringResource(R.string.modem_log_saved_in, into),
                                            style = AppType.xsSemibold, color = colors.emerald, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp),
                                        )
                                    } else {
                                        AppButton(stringResource(R.string.modem_log_save), { naming = Naming.SaveLive(log, LogStore.stamp(log.firstAt), store.savedWhenEnded(log.file)) }, icon = R.drawable.ic_floppy, height = 36.dp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val saved = session != null && (entries.firstOrNull { it.key == session.file.path }?.saved == true || store.isSaved(session.file))
            // A saved log keeps being written to; this ends it, and the next reading starts a new one
            // (ModemMonitor.startNewLog).
            com.efira.app.ui.filters.Reveal(saved) {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AnimatedContent(recordFolder, Modifier.weight(1f), transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) using SizeTransform(clip = false) }, label = "record-into") { into ->
                        Text(
                            if (into == null) stringResource(R.string.modem_log_new_hint) else stringResource(R.string.modem_log_record_into_hint, into),
                            style = AppType.xs, color = colors.mutedForeground,
                        )
                    }
                    AppButton(
                        stringResource(R.string.modem_log_new),
                        { lastLog[0]?.let(modem::startNewLog)?.let { ending -> scope.launch { ending.join(); refresh++ } } },
                        kind = ButtonKind.OUTLINE, icon = R.drawable.ic_plus, height = 34.dp, iconGap = 8.dp, contentPadding = PaddingValues(horizontal = 12.dp),
                    )
                }
            }
            if (session?.writeFailed == true) Text(stringResource(R.string.modem_log_write_failed), style = AppType.xs, color = colors.destructive, modifier = Modifier.padding(top = 4.dp))
        }
        val others = entries.filter { it.key != session?.file?.path }
        val search = remember(query) { LogSearch(query) }
        val finding = !search.empty
        val shown = remember(listing, session, search, sort, descending) { ordered(others.filter(search::matches), sort, descending) }
        val saved = shown.filter { it.saved }
        val recent = shown.filter { !it.saved }
        val byFolder = saved.groupBy { it.folder?.lowercase() }
        // While searching, only the folders with a log found or a name that matches; all of them open.
        val shownFolders = remember(folders, byFolder, search, sort, descending) {
            orderedFolders(folders.filter { !finding || byFolder.containsKey(it.lowercase()) || search.matchesFolder(it) }, byFolder, sort, descending)
        }
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
        AnimatedVisibility(
            listing != null, Modifier.weight(1f, fill = false),
            enter = expandVertically(tween(LIST_IN_MS, easing = FoldEase), expandFrom = Alignment.Top) + fadeIn(tween(LIST_IN_MS, delayMillis = 40, easing = FoldEase)),
            exit = fadeOut(tween(FOLD_MS)),
            label = "logs-list",
        ) {
            LazyColumn(Modifier.animateContentSize(tween(FOLD_MS, easing = FoldEase))) {
                if (others.size > 1) {
                    // The search beside the orders, low in the sheet: within the thumb's reach, not up by the title.
                    item(key = "sort") { SortRow(sort, descending, ::sortBy, searching || query.isNotEmpty(), ::flipSearch, Modifier.animateItem(RowFade, RowMove, RowGone)) }
                    item(key = "search") {
                        com.efira.app.ui.filters.Reveal(searching, Modifier.animateItem(RowFade, RowMove, RowGone)) {
                            LogSearchField(query, { query = it }, focusAsked) { focusAsked = false }
                        }
                    }
                }
                if (finding && shown.isEmpty() && shownFolders.isEmpty()) {
                    item(key = "found:none") {
                        Text(
                            stringResource(R.string.modem_log_search_none, query.trim()), style = AppType.xs, color = colors.mutedForeground,
                            modifier = Modifier.animateItem(RowFade, RowMove, RowGone).padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
                val savedOpen = finding || SAVED !in shut
                if (!finding || saved.isNotEmpty() || shownFolders.isNotEmpty()) {
                    item(key = "group:saved") {
                        GroupHeader(stringResource(R.string.modem_log_saved_group), saved.size, savedOpen, { if (!finding) flipGroup(SAVED) }, Modifier.animateItem(RowFade, RowMove, RowGone))
                    }
                }
                if (savedOpen) {
                    if (!finding && saved.isEmpty() && folders.isEmpty()) {
                        item(key = "saved:none") {
                            Text(
                                stringResource(R.string.modem_log_none), style = AppType.xs, color = colors.mutedForeground,
                                modifier = Modifier.animateItem(RowFade, RowMove, RowGone).padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    }
                    for (folder in shownFolders) {
                        val logs = byFolder[folder.lowercase()].orEmpty()
                        val folderOpen = finding || folder.lowercase() in opened
                        item(key = "folder:${folder.lowercase()}") {
                            LogFolderRow(
                                folder, logs, folderOpen, folder.equals(recordFolder, ignoreCase = true),
                                { if (!finding) openFolder(folder, !folderOpen) }, { folderActing = folder }, Modifier.animateItem(RowFade, RowMove, RowGone),
                            )
                        }
                        if (!folderOpen) continue
                        if (logs.isEmpty()) {
                            item(key = "empty:${folder.lowercase()}") {
                                Text(
                                    stringResource(R.string.modem_log_folder_empty), style = AppType.xs, color = colors.mutedForeground,
                                    modifier = Modifier.animateItem(RowFade, RowMove, RowGone).padding(start = 16.dp + IN_FOLDER, end = 16.dp, top = 2.dp, bottom = 8.dp),
                                )
                            }
                        }
                        items(logs, key = { "log:" + it.key }) { entry ->
                            EntryRow(entry, { open(entry) }, { acting = entry }, Modifier.animateItem(RowFade, RowMove, RowGone), indent = IN_FOLDER)
                        }
                    }
                    items(byFolder[null].orEmpty(), key = { "log:" + it.key }) { entry ->
                        EntryRow(entry, { open(entry) }, { acting = entry }, Modifier.animateItem(RowFade, RowMove, RowGone))
                    }
                }
                if (recent.isNotEmpty() || (othersHidden && !finding)) {
                    val recentOpen = finding || RECENT !in shut
                    item(key = "group:recent") {
                        GroupHeader(stringResource(R.string.modem_log_recent_group), recent.size, recentOpen, { if (!finding) flipGroup(RECENT) }, Modifier.animateItem(RowFade, RowMove, RowGone))
                    }
                    if (recentOpen) {
                        items(recent, key = { "log:" + it.key }) { entry ->
                            EntryRow(entry, { open(entry) }, { acting = entry }, Modifier.animateItem(RowFade, RowMove, RowGone))
                        }
                        if (othersHidden && !finding) item(key = "recent:others") { OthersRow(store.othersPlace, reachOthers, Modifier.animateItem(RowFade, RowMove, RowGone)) }
                    }
                }
                if (!finding) item(key = "links") { Column(Modifier.animateItem(RowFade, RowMove, RowGone)) { com.efira.app.links.MlogLinksGroup(refresh) } } // links on efira.app
                item(key = "foot") {
                    Column(Modifier.animateItem(RowFade, RowMove, RowGone)) {
                        Spacer(Modifier.height(8.dp))
                        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                        FolderRow(store.folderName(), custom = store.folder != null, { pickFolder(store.folder) }) {
                            val before = store.folder
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    store.setFolder(null)
                                    before?.let { runCatching { context.contentResolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
                                }
                                refresh++
                            }
                        }
                        // Already known from the listing; no disk access here.
                        val unsavedWhere = remember(listing) { store.unsavedName() }
                        CardNote(unsavedWhere?.let { stringResource(R.string.modem_log_recent_note_where, it) } ?: stringResource(R.string.modem_log_recent_note))
                        Text(
                            stringResource(if (unsavedWhere != null) R.string.modem_log_total_here else R.string.modem_log_total, sizeText(entries.sumOf { it.size })),
                            style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
        // The search's keyboard: the list ends above it, so what is found stays in sight while typing.
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
    }

    EntryActions(
        acting, { acting = null },
        isLive = acting?.key == live?.file?.path,
        store = store,
        sweep = services.logSweep,
        onOpen = { entry -> acting = null; open(entry) },
        onTrim = { entry -> acting = null; open(entry, trim = true) },
        onSave = { entry -> acting = null; naming = Naming.Save(entry, store.defaultName(entry)) },
        onRename = { entry -> acting = null; naming = Naming.Rename(entry, entry.name) },
        onMove = { entry -> acting = null; moving = entry },
        onShare = { entry ->
            acting = null
            // An anonymous copy is shared as is.
            if (entry.anonymous) send(context, store.shareUri(entry), entry.name) else copying = Copying.Share(entry)
        },
        onAnonymous = { entry -> acting = null; copying = Copying.Save(entry) },
        onExported = { uri, name ->
            acting = null
            send(context, uri, name)
        },
        onDelete = { entry ->
            acting = null
            change { store.delete(entry) }
        },
    )

    MoveSheet(
        moving, folders, { moving = null },
        onMove = { entry, folder -> moving = null; move(entry, folder) },
        onNew = { entry -> moving = null; editing = FolderEdit.New(setOf(entry.key)) },
    )

    FolderActions(
        folderActing, { folderActing = null },
        recording = folderActing.equals(recordFolder, ignoreCase = true) && folderActing != null,
        onRename = { folder -> folderActing = null; naming = Naming.RenameFolder(folder) },
        onFill = { folder -> folderActing = null; editing = FolderEdit.Fill(folder) },
        onRecord = { folder, on ->
            folderActing = null
            if (on) openFolder(folder, true)
            change { modem.recordInto(if (on) folder else null) }
        },
        onDelete = { folder ->
            folderActing = null
            openFolder(folder, false)
            change { modem.dropLogFolder(folder) }
        },
    )

    FolderSheet(editing, entries.filter { it.key != live?.file?.path }, { editing = null }) { request, name, record, picked ->
        editing = null
        val target = when (request) {
            is FolderEdit.New -> LogStore.clean(name)
            is FolderEdit.Fill -> request.folder
        }
        if (SAVED in shut) flipGroup(SAVED)
        openFolder(target, true)
        change {
            val folder = if (request is FolderEdit.New) store.createFolder(name) else target
            // Unsaved sessions are saved into the folder under their default name.
            for (entry in picked) if (entry.saved) store.moveTo(entry, folder) else store.save(entry, store.defaultName(entry), folder)
            if (record) modem.recordInto(folder)
        }
    }

    CopySheet(
        copying, { copying = null }, services,
        isLive = copying?.entry?.key == live?.file?.path,
        onSend = { uri, name ->
            copying = null
            send(context, uri, name)
        },
        onSaved = {
            copying = null
            refresh++
        },
        onLink = { uri, size, name, anonymous -> copying = null; linking = com.efira.app.links.MlogOutgoing(uri, size, name, anonymous) },
    )
    com.efira.app.links.MlogLinkSheet(linking) { linking = null; refresh++ }

    NameSheet(naming, folders, store.lastFolder, { naming = null }) { request, name, into ->
        naming = null
        when (request) {
            is Naming.Save, is Naming.SaveLive -> {
                store.lastFolder = into
                if (into != null) openFolder(into, true)
            }
            is Naming.RenameFolder -> if (request.folder.lowercase() in opened) {
                openFolder(request.folder, false)
                openFolder(LogStore.clean(name), true)
            }
            is Naming.Rename -> Unit
        }
        // Off the main thread: saving into the chosen folder copies the log.
        change {
            when (request) {
                is Naming.SaveLive -> modem.saveSession(request.session, name, into)
                is Naming.Save -> store.save(request.entry, name, into)
                is Naming.Rename -> store.rename(request.entry, name)
                is Naming.RenameFolder -> modem.renameLogFolder(request.folder, name)
            }
        }
    }
}

/** Height of the line under «Recording now»: a log's name and its meta, or two lines of a question. */
private val LIVE_ROW = 40.dp

/** How long a search outlives the sheet's closing, ms: past its way out. */
private const val SEARCH_KEPT_MS = 400L

/**
 * The logs sheet's orders; [firstDescending]: the way the first tap sorts (newest, biggest, longest first; names A to Z),
 * a tap again the other way round.
 */
internal enum class LogSort(val label: Int, val firstDescending: Boolean) {
    DATE(R.string.modem_log_sort_date, true),
    SIZE(R.string.modem_log_sort_size, true),
    DURATION(R.string.modem_log_sort_duration, true),
    NAME(R.string.modem_log_sort_name, false);

    companion object {
        fun of(name: String?): LogSort = values().firstOrNull { it.name == name } ?: DATE
    }
}

private fun length(entry: LogStore.Entry): Long {
    val from = entry.startedAt ?: return 0L
    return (entry.endedAt ?: from) - from
}

/** [list] in the [sort] order; equal ones newest first. */
private fun ordered(list: List<LogStore.Entry>, sort: LogSort, descending: Boolean): List<LogStore.Entry> {
    val key: Comparator<LogStore.Entry> = when (sort) {
        LogSort.DATE -> compareBy { it.startedAt ?: 0L }
        LogSort.SIZE -> compareBy { it.size }
        LogSort.DURATION -> compareBy(::length)
        LogSort.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    }
    return list.sortedWith((if (descending) key.reversed() else key).thenByDescending { it.startedAt ?: 0L })
}

/**
 * The folders in the [sort] order of what is in them ([byFolder]): the newest log, the size or length of them all; by
 * name, their own. Empty folders last but by name, which has none to go by.
 */
private fun orderedFolders(folders: List<String>, byFolder: Map<String?, List<LogStore.Entry>>, sort: LogSort, descending: Boolean): List<String> {
    fun logs(folder: String) = byFolder[folder.lowercase()].orEmpty()
    val byName = compareBy(String.CASE_INSENSITIVE_ORDER) { folder: String -> folder }
    if (sort == LogSort.NAME) return folders.sortedWith(if (descending) byName.reversed() else byName)
    val key: Comparator<String> = when (sort) {
        LogSort.SIZE -> compareBy { folder -> logs(folder).sumOf { it.size } }
        LogSort.DURATION -> compareBy { folder -> logs(folder).sumOf(::length) }
        else -> compareBy { folder -> logs(folder).maxOfOrNull { it.startedAt ?: 0L } ?: 0L }
    }
    return folders.sortedWith(compareBy<String> { logs(it).isEmpty() }.then(if (descending) key.reversed() else key).then(byName))
}

/**
 * The logs sheet's search: every word of it in a log's name, folder, phone or start day ("07.12", "2026-12-07"), any
 * case. An anonymous copy's day is made up, so it is not searched.
 */
private class LogSearch(query: String) {
    private val words = query.lowercase(Locale.ROOT).split(' ', '\t', '\n').filter { it.isNotBlank() }
    private val days = SimpleDateFormat("dd.MM.yyyy yyyy-MM-dd", Locale.US)
    val empty: Boolean get() = words.isEmpty()

    fun matches(entry: LogStore.Entry): Boolean {
        if (empty) return true
        val text = buildString {
            append(entry.name)
            entry.folder?.let { append(' ').append(it) }
            entry.device?.let { append(' ').append(it) }
            if (!entry.anonymous) entry.startedAt?.let { append(' ').append(days.format(Date(it))) }
        }.lowercase(Locale.ROOT)
        return words.all { it in text }
    }

    fun matchesFolder(name: String): Boolean = !empty && name.lowercase(Locale.ROOT).let { folder -> words.all { it in folder } }
}

@Composable
private fun LogSearchField(query: String, onQuery: (String) -> Unit, focusAsked: Boolean, onFocused: () -> Unit) {
    val colors = appColors
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val asked = remember { androidx.compose.ui.focus.FocusRequester() }
    AppTextField(
        query, onQuery, stringResource(R.string.modem_log_search_hint),
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp).focusRequester(asked),
        icon = R.drawable.ic_search,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(autoCorrectEnabled = false, imeAction = androidx.compose.ui.text.input.ImeAction.Search),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { focus.clearFocus() }),
        trailing = if (query.isNotEmpty()) ({
            Box(Modifier.size(24.dp).pressable({ onQuery("") }, shape = CircleShape), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 14.dp)
            }
        }) else null,
    )
    LaunchedEffect(focusAsked) {
        if (focusAsked) {
            asked.requestFocus()
            onFocused()
        }
    }
}

@Composable
private fun SortRow(sort: LogSort, descending: Boolean, onSort: (LogSort) -> Unit, searchLit: Boolean, onSearch: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (by in LogSort.values()) SortChip(stringResource(by.label), by == sort, descending) { onSort(by) }
        }
        SearchToggle(searchLit, onSearch)
    }
}

/** Opens and closes the search; tinted as the order in use while it is open or holds words. */
@Composable
private fun SearchToggle(lit: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    val on by animateFloatAsState(if (lit) 1f else 0f, tween(FOLD_MS), label = "log-search")
    Box(
        Modifier
            .padding(start = 6.dp)
            .size(width = 36.dp, height = CHIP_HEIGHT)
            .background(lerp(colors.foreground.copy(alpha = if (colors.isDark) 0.07f else 0.045f), colors.primary.copy(alpha = 0.16f), on), shape)
            .border(1.dp, colors.primary.copy(alpha = 0.45f * on), shape)
            .pressable(onClick, shape = shape, pressedScale = 0.96f),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(R.drawable.ic_search, tint = lerp(colors.mutedForeground, colors.foreground, on), size = 15.dp, description = stringResource(R.string.modem_log_search))
    }
}

/** The order and search buttons' height. */
private val CHIP_HEIGHT = 28.dp

/** An order to sort by; the one in use tinted, with a chevron down (newest, biggest, last name first) or up. */
@Composable
private fun SortChip(label: String, active: Boolean, descending: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    val on by animateFloatAsState(if (active) 1f else 0f, tween(FOLD_MS), label = "log-sort")
    val turn by animateFloatAsState(if (descending) 0f else 180f, tween(FOLD_MS), label = "log-sort-turn")
    val ink = lerp(colors.mutedForeground, colors.foreground, on)
    Row(
        Modifier
            .background(lerp(colors.foreground.copy(alpha = if (colors.isDark) 0.07f else 0.045f), colors.primary.copy(alpha = 0.16f), on), shape)
            .border(1.dp, colors.primary.copy(alpha = 0.45f * on), shape)
            .pressable(onClick, shape = shape, pressedScale = 0.96f)
            .height(CHIP_HEIGHT)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = AppType.xsMedium, color = ink, maxLines = 1)
        androidx.compose.animation.AnimatedVisibility(
            active,
            enter = androidx.compose.animation.expandHorizontally(tween(FOLD_MS, easing = FoldEase), expandFrom = Alignment.Start) + fadeIn(tween(FOLD_MS)),
            exit = androidx.compose.animation.shrinkHorizontally(tween(FOLD_MS, easing = FoldEase), shrinkTowards = Alignment.Start) + fadeOut(tween(150)),
        ) {
            AppIcon(R.drawable.ic_arrow_down, Modifier.padding(start = 4.dp).rotate(turn), tint = ink, size = 11.dp)
        }
    }
}

/** Group keys as stored in [LogStore.shutGroups]. */
private const val SAVED = "saved"
private const val RECENT = "recent"

private val IN_FOLDER = 30.dp

/** Fold and row animation time, matching SignallingPage's filter tree. */
private const val FOLD_MS = 200

private const val LIST_IN_MS = 260

/** Delay before the first listing, to stay out of the way of app start. */
private const val WARM_MS = 3_000L
private val FoldEase = androidx.compose.animation.core.CubicBezierEasing(0f, 0f, 0.2f, 1f)
private val RowFade = tween<Float>(FOLD_MS, easing = FoldEase)
private val RowMove = tween<androidx.compose.ui.unit.IntOffset>(FOLD_MS, easing = FoldEase)
private val RowGone = tween<Float>(150, easing = FoldEase)

private fun send(context: Context, uri: Uri, name: String) {
    val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

internal fun logFailure(context: Context, failure: Exception): String = when (failure) {
    is LogFormat.NotALog -> context.getString(R.string.modem_log_not_log)
    is com.efira.app.modem.log.RawImport.Refused -> context.getString(R.string.modem_log_raw_failed, failure.reason)
    is LogFormat.NewerFormat -> context.getString(R.string.modem_log_newer)
    is LogStore.EmptyLog -> context.getString(R.string.modem_log_empty)
    is AnonymousLog.Leak -> context.getString(R.string.modem_log_anonymous_failed, failure.message.orEmpty())
    else -> context.getString(R.string.modem_log_open_failed, failure.message ?: failure.javaClass.simpleName)
}

/** Opens a log another app sent; it is copied at once, while the app may still read [uri]. */
internal fun openSentLog(context: Context, services: EfiraApp.Services, uri: Uri) {
    val app = context.applicationContext
    val player = services.modemPlayer
    player.openSent({ failure -> Toast.makeText(app, logFailure(app, failure), Toast.LENGTH_LONG).show() }) { reading ->
        services.modem.logs.imported(uri, keep = player.cursor.value?.log, reading = reading)
    }
}

private sealed class Naming(val initial: String) {
    /** [later]: the log moves to the saved logs only when recording ends ([LogStore.savedWhenEnded]). */
    class SaveLive(val session: ModemSession, initial: String, val later: Boolean) : Naming(initial)
    class Save(val entry: LogStore.Entry, initial: String) : Naming(initial)
    class Rename(val entry: LogStore.Entry, initial: String) : Naming(initial)
    class RenameFolder(val folder: String) : Naming(folder)
}

/** A new folder, with logs preselected by key, or an existing one to fill ([Fill]). */
private sealed class FolderEdit {
    class New(val picked: Set<String> = emptySet()) : FolderEdit()
    class Fill(val folder: String) : FolderEdit()
}

private val HeaderShape = RoundedCornerShape(10.dp)

/** Share a log, or save an anonymous copy of it. */
private sealed class Copying(val entry: LogStore.Entry) {
    class Share(entry: LogStore.Entry) : Copying(entry)
    class Save(entry: LogStore.Entry) : Copying(entry)
}

/**
 * Shares a log as is or as an anonymous copy ([com.efira.app.modem.log.AnonymousLog]), or saves such a copy. The copy
 * is made here with progress; closing the sheet cancels it.
 */
@Composable
private fun CopySheet(
    request: Copying?,
    onDismiss: () -> Unit,
    services: EfiraApp.Services,
    isLive: Boolean,
    onSend: (Uri, String) -> Unit,
    onSaved: () -> Unit,
    onLink: ((Uri, Long, String, Boolean) -> Unit)? = null, // a link on efira.app
) {
    val colors = appColors
    val context = LocalContext.current
    val store = services.modem.logs
    val shown = remember { mutableStateOf<Copying?>(null) }
    request?.let { shown.value = it }
    val switch = services.settings.modemShareAnonymous
    val wanted by switch.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val copyName = stringResource(R.string.modem_log_anonymous_name)
    var name by remember(request) { mutableStateOf(copyName) }
    var making by remember { mutableStateOf<Float?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var failure by remember(request) { mutableStateOf<String?>(null) }

    fun stop() {
        job?.cancel()
        job = null
        making = null
    }

    fun make(entry: LogStore.Entry, done: suspend (File) -> Unit) {
        failure = null
        making = 0f
        job = scope.launch {
            try {
                val copy = withContext(Dispatchers.Default) {
                    store.anonymous(entry, isLive, keep = services.modemPlayer.cursor.value?.log, services.modem.decoder) {
                        ensureActive()
                        making = it
                    }
                }
                done(copy)
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (wrong: Exception) {
                failure = logFailure(context, wrong)
            } finally {
                making = null
            }
        }
    }
    // Cancel the copy when the sheet closes.
    LaunchedEffect(request) { if (request == null) stop() }

    GlassModalSheet(request != null, onDismiss, cornerRadius = 14.dp) {
        val item = shown.value ?: return@GlassModalSheet
        val share = item is Copying.Share
        val anonymous = !share || wanted
        Text(
            stringResource(if (share) R.string.modem_log_share_title else R.string.modem_log_anonymous_save),
            style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
        )
        Hairline(colors.border)
        if (share) SwitchRow(stringResource(R.string.modem_log_anonymous), stringResource(R.string.modem_log_anonymous_hint), wanted, enabled = making == null) { switch.set(it) }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = if (share) 2.dp else 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!share) AppTextField(name, { name = it }, stringResource(R.string.modem_log_name), Modifier.fillMaxWidth())
            if (anonymous) {
                for (line in listOf(R.string.modem_log_anonymous_out, R.string.modem_log_anonymous_in, R.string.modem_log_anonymous_limit)) {
                    Text(stringResource(line), style = AppType.xs, color = colors.mutedForeground)
                }
            } else {
                Text(stringResource(R.string.modem_log_not_anonymous), style = AppType.xs, color = colors.amber)
                Text(stringResource(R.string.modem_log_not_anonymous_hint), style = AppType.xs, color = colors.mutedForeground)
            }
            failure?.let { Text(it, style = AppType.xs, color = colors.destructive) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppButton(stringResource(R.string.modem_log_cancel), { if (making != null) stop() else onDismiss() }, Modifier.weight(1f), kind = ButtonKind.OUTLINE, height = 38.dp)
                val progress = making
                AppButton(
                    if (progress != null) stringResource(R.string.modem_log_anonymous_making, (progress * 100).toInt().coerceIn(0, 100))
                    else stringResource(if (share) R.string.modem_log_share else R.string.modem_log_save),
                    {
                        when {
                            !share -> make(item.entry) { copy ->
                                withContext(Dispatchers.IO) { store.saveCopy(copy, name, item.entry.folder) }
                                onSaved()
                            }
                            anonymous -> make(item.entry) { copy -> onSend(store.shareUri(copy), copyName) }
                            else -> onSend(store.shareUri(item.entry), item.entry.name)
                        }
                    },
                    Modifier.weight(1f),
                    enabled = progress == null && (share || LogStore.clean(name).isNotEmpty()), height = 38.dp,
                )
            }
            // Upload to efira.app (the log or its anonymous copy), password-protected there.
            if (share && onLink != null) {
                AppButton(stringResource(R.string.mlog_link), {
                    if (anonymous) make(item.entry) { copy -> onLink(store.shareUri(copy), copy.length(), copyName, true) }
                    else onLink(store.shareUri(item.entry), item.entry.size, item.entry.name, false)
                }, Modifier.fillMaxWidth(), kind = ButtonKind.OUTLINE, enabled = making == null, height = 38.dp, trailingIcon = R.drawable.ic_external)
            }
        }
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
    }
}

/**
 * SAF folder picker; the returned function takes the folder to start in. Takes persistable write access, releases the
 * previous folder's, and calls [onDone] once the logs have moved.
 */
@Composable
private fun rememberLogFolderPicker(store: LogStore, onFailed: (Exception) -> Unit, onDone: () -> Unit): (Uri?) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val done by rememberUpdatedState(onDone)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            context.contentResolver.takePersistableUriPermission(tree, flags)
        } catch (failure: Exception) {
            onFailed(failure)
            return@rememberLauncherForActivityResult
        }
        val before = store.folder
        scope.launch {
            withContext(Dispatchers.IO) {
                store.setFolder(tree)
                before?.takeIf { it != tree }?.let { runCatching { context.contentResolver.releasePersistableUriPermission(it, flags) } }
            }
            done()
        }
    }
    return { initial -> launcher.launch(initial) }
}

/** Asks for access to the folder with other installs' sessions ([LogStore.othersHidden]); [onDone] once it is given. */
@Composable
private fun rememberOthersAccess(store: LogStore, onFailed: (Exception) -> Unit, onDone: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val done by rememberUpdatedState(onDone)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@rememberLauncherForActivityResult
        if (!store.reachesOthers(tree)) {
            Toast.makeText(context, context.getString(R.string.modem_log_others_wrong, store.othersPlace), Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        try {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (failure: Exception) {
            onFailed(failure)
            return@rememberLauncherForActivityResult
        }
        done()
    }
    return { launcher.launch(store.othersAt) }
}

/**
 * One-time notice, once [allowed], on where saved logs go. Skipped if a folder is already chosen or the app can't write
 * to Documents.
 */
@Composable
internal fun LogsHomeNotice(allowed: Boolean, services: EfiraApp.Services) {
    val colors = appColors
    val context = LocalContext.current
    val store = services.modem.logs
    var home by remember { mutableStateOf<String?>(null) }
    val shown = remember { mutableStateOf<String?>(null) }
    home?.let { shown.value = it }
    LaunchedEffect(allowed) {
        if (!allowed || store.homeNoticed || store.folder != null) return@LaunchedEffect
        home = withContext(Dispatchers.IO) { store.folderName() }
    }
    fun seen() {
        store.homeNoticed = true
        home = null
    }
    val pick = rememberLogFolderPicker(store, { failure -> Toast.makeText(context, context.getString(R.string.modem_log_failed, failure.message ?: failure.javaClass.simpleName), Toast.LENGTH_LONG).show() }) {}
    GlassModalSheet(home != null, ::seen, cornerRadius = 14.dp) {
        val where = shown.value ?: return@GlassModalSheet
        Text(stringResource(R.string.modem_log_home_title), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp))
        Hairline(colors.border)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppIcon(R.drawable.ic_folder, tint = colors.primary, size = 20.dp)
                Text(where, style = AppType.base.copy(fontWeight = FontWeight(600)), color = colors.foreground)
            }
            Text(stringResource(R.string.modem_log_home_text, where), style = AppType.sm, color = colors.foreground)
            Text(stringResource(R.string.modem_log_home_recent), style = AppType.xs, color = colors.mutedForeground)
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppButton(stringResource(R.string.modem_log_home_change), {
                    seen()
                    pick(null)
                }, Modifier.weight(1f), kind = ButtonKind.OUTLINE, height = 38.dp)
                AppButton(stringResource(R.string.modem_log_home_ok), ::seen, Modifier.weight(1f), height = 38.dp)
            }
        }
    }
}

@Composable
private fun FolderRow(where: String?, custom: Boolean, onPick: () -> Unit, onReset: () -> Unit) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.modem_log_folder), style = AppType.xs, color = colors.mutedForeground)
            Text(where ?: stringResource(R.string.modem_log_folder_app), style = AppType.smMedium, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (custom) AppButton(stringResource(R.string.modem_log_folder_reset), onReset, kind = ButtonKind.OUTLINE, height = 34.dp)
        AppButton(stringResource(R.string.modem_log_folder_pick), onPick, kind = ButtonKind.OUTLINE, height = 34.dp)
    }
}

@Composable
private fun GroupHeader(title: String, count: Int, open: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    Row(
        modifier.padding(top = 3.dp).fillMaxWidth().pressable(onToggle, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 19.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = AppType.xs, color = colors.mutedForeground)
        AnimatedContent(count, transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) }, label = "group-count") { shown ->
            Text(if (shown > 0) "  $shown" else "", style = AppType.xs, color = colors.mutedForeground.copy(alpha = 0.6f))
        }
        Spacer(Modifier.weight(1f))
        com.efira.app.ui.filters.FoldArrow(open, colors.mutedForeground, 14.dp)
    }
}

@Composable
private fun LogFolderRow(name: String, logs: List<LogStore.Entry>, open: Boolean, recording: Boolean, onToggle: () -> Unit, onMore: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val tint by androidx.compose.animation.animateColorAsState(if (recording) colors.primary else colors.foreground, tween(FOLD_MS), label = "folder-recording")
    Row(
        modifier.fillMaxWidth().pressable(onToggle, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(R.drawable.ic_folder, tint = tint, size = 18.dp)
        Column(Modifier.weight(1f)) {
            Text(name, style = AppType.smMedium, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val parts = listOfNotNull(
                pluralStringResource(R.plurals.modem_log_count, logs.size, logs.size),
                logs.takeIf { it.isNotEmpty() }?.let { sizeText(it.sumOf { entry -> entry.size }) },
            ).joinToString(" · ")
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.animation.AnimatedVisibility(
                    recording,
                    enter = androidx.compose.animation.expandHorizontally(tween(FOLD_MS, easing = FoldEase), expandFrom = Alignment.Start) + fadeIn(tween(FOLD_MS)),
                    exit = androidx.compose.animation.shrinkHorizontally(tween(FOLD_MS, easing = FoldEase), shrinkTowards = Alignment.Start) + fadeOut(tween(150)),
                ) {
                    Text(stringResource(R.string.modem_log_recording_here) + " · ", style = AppType.xs, color = colors.primary, maxLines = 1)
                }
                Text(parts, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        com.efira.app.ui.filters.FoldArrow(open, colors.mutedForeground, 14.dp)
        Box(Modifier.size(40.dp).pressable(onMore, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_more, tint = colors.mutedForeground, size = 18.dp)
        }
    }
}

@Composable
private fun EntryRow(entry: LogStore.Entry, onOpen: () -> Unit, onMore: () -> Unit, modifier: Modifier = Modifier, indent: Dp = 0.dp) {
    val colors = appColors
    Row(
        modifier.fillMaxWidth().pressable(onOpen, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp + indent, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(R.drawable.ic_file, tint = colors.mutedForeground, size = 18.dp)
        Column(Modifier.weight(1f)) {
            Text(entry.name, style = AppType.smMedium, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(entryMeta(entry), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.size(40.dp).pressable(onMore, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_more, tint = colors.mutedForeground, size = 18.dp)
        }
    }
}

/** Sessions of another install in [place], out of this one's reach until the user gives access to it. */
@Composable
private fun OthersRow(place: String, onReach: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    Row(
        modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(R.drawable.ic_view_off, tint = colors.mutedForeground, size = 18.dp)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.modem_log_others), style = AppType.smMedium, color = colors.foreground)
            Text(stringResource(R.string.modem_log_others_hint, place), style = AppType.xs, color = colors.mutedForeground)
        }
        AppButton(stringResource(R.string.modem_log_others_access), onReach, kind = ButtonKind.OUTLINE, height = 34.dp, contentPadding = PaddingValues(horizontal = 12.dp))
    }
}

@Composable
private fun entryMeta(entry: LogStore.Entry): String {
    val from = entry.startedAt
    return listOfNotNull(
        // An anonymous copy's date is made up.
        if (entry.anonymous) stringResource(R.string.modem_log_anonymous_mark) else from?.let { whenRan(it, entry.endedAt ?: it) },
        if (entry.others) stringResource(R.string.modem_log_others_mark) else null,
        if (from != null && entry.endedAt != null) span(entry.endedAt - from) else null,
        sizeText(entry.size),
    ).joinToString(" · ")
}

@Composable
private fun EntryActions(
    entry: LogStore.Entry?,
    onDismiss: () -> Unit,
    isLive: Boolean,
    store: LogStore,
    sweep: LogSweep,
    onOpen: (LogStore.Entry) -> Unit,
    onTrim: (LogStore.Entry) -> Unit,
    onSave: (LogStore.Entry) -> Unit,
    onRename: (LogStore.Entry) -> Unit,
    onMove: (LogStore.Entry) -> Unit,
    onShare: (LogStore.Entry) -> Unit,
    onAnonymous: (LogStore.Entry) -> Unit,
    onExported: (Uri, String) -> Unit,
    onDelete: (LogStore.Entry) -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    val shown = remember { mutableStateOf<LogStore.Entry?>(null) }
    entry?.let { shown.value = it }
    var confirming by remember(entry) { mutableStateOf(false) }
    // Raw export runs here with progress; closing the sheet or starting a delete cancels it.
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf<Float?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var failure by remember(entry) { mutableStateOf<String?>(null) }
    fun stop() {
        job?.cancel()
        job = null
        exporting = null
    }
    fun export(item: LogStore.Entry) {
        failure = null
        exporting = 0f
        job = scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    // On cancel, the conversion stops at the next chunk and its partial file is deleted.
                    store.diagFile(item) {
                        ensureActive()
                        exporting = it
                    }
                }
                onExported(store.shareUri(file), file.name)
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (wrong: Exception) {
                failure = logFailure(context, wrong)
            } finally {
                exporting = null
            }
        }
    }
    LaunchedEffect(entry, confirming) { if (entry == null || confirming) stop() }
    // Collecting goes on without the sheet; what came of it is told once.
    val swept by sweep.state.collectAsStateWithLifecycle()
    val collecting by sweep.allowed.collectAsStateWithLifecycle()
    DisposableEffect(entry?.key) { onDispose { if (sweep.state.value?.let { !it.running && it.logs.size == 1 } == true) sweep.stop() } }
    GlassModalSheet(entry != null, onDismiss, cornerRadius = 14.dp) {
        val item = shown.value ?: return@GlassModalSheet
        Text(item.name, style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp))
        Hairline(colors.border)
        AnimatedContent(confirming, transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) using SizeTransform(clip = false) }, label = "log-actions") { asking ->
            Column {
                if (asking) {
                    Text(stringResource(R.string.modem_log_delete_confirm, item.name), style = AppType.sm, color = colors.foreground, modifier = Modifier.padding(16.dp))
                    Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppButton(stringResource(R.string.modem_log_cancel), { confirming = false }, kind = ButtonKind.OUTLINE, height = 38.dp)
                        AppButton(stringResource(R.string.modem_log_delete), { onDelete(item) }, icon = R.drawable.ic_delete, height = 38.dp)
                    }
                } else {
                    ActionRow(R.drawable.ic_view, stringResource(R.string.modem_log_open)) { onOpen(item) }
                    ActionRow(R.drawable.ic_scissors, stringResource(R.string.modem_trim)) { onTrim(item) }
                    if (!item.saved) ActionRow(R.drawable.ic_floppy, stringResource(R.string.modem_log_save)) { onSave(item) }
                    if (item.saved && !isLive) ActionRow(R.drawable.ic_edit, stringResource(R.string.modem_log_rename)) { onRename(item) }
                    if (item.saved && !isLive) ActionRow(R.drawable.ic_folder, stringResource(R.string.modem_log_move)) { onMove(item) }
                    ActionRow(R.drawable.ic_share, stringResource(R.string.modem_log_share)) { onShare(item) }
                    // Raw diagnostics for desktop decoders. The export format comes from the first record, pre-read by
                    // LogsSheet or read here.
                    val diag by produceState(store.knownDiagExtension(item), item.key) {
                        if (value == null && item.diag) value = withContext(Dispatchers.IO) { runCatching { store.diagExtension(item) }.getOrNull() }
                    }
                    AnimatedVisibility(
                        diag != null,
                        enter = expandVertically(tween(FOLD_MS, easing = FoldEase), expandFrom = Alignment.Top) + fadeIn(tween(FOLD_MS)),
                        exit = shrinkVertically(tween(FOLD_MS, easing = FoldEase)) + fadeOut(tween(150)),
                        label = "diag-row",
                    ) {
                        diag?.let { DiagRow(it, exporting, failure, { export(item) }, { stop() }) }
                    }
                    AnimatedVisibility(
                        collecting && !item.anonymous && !isLive,
                        enter = expandVertically(tween(FOLD_MS, easing = FoldEase), expandFrom = Alignment.Top) + fadeIn(tween(FOLD_MS)),
                        exit = shrinkVertically(tween(FOLD_MS, easing = FoldEase)) + fadeOut(tween(150)),
                        label = "collect-row",
                    ) {
                        val mine = swept?.takeIf { it.logs == listOf(item.key) }
                        JobRow(
                            R.drawable.ic_add_circle, stringResource(R.string.modem_log_collect),
                            when {
                                mine == null || mine.running || mine.failed > 0 -> stringResource(R.string.modem_log_collect_hint)
                                mine.cells > 0 -> stringResource(R.string.modem_log_collected, mine.cells)
                                else -> stringResource(R.string.modem_log_collected_none)
                            },
                            { stringResource(R.string.modem_log_collecting, it) }, mine?.takeIf { it.running }?.share,
                            if (mine?.failed == 1) stringResource(R.string.modem_log_collect_failed) else null,
                            // Other logs are being gone through: those first.
                            enabled = swept?.running != true, onStart = { sweep.start(listOf(item)) }, onStop = sweep::stop,
                        )
                    }
                    if (!item.anonymous) ActionRow(R.drawable.ic_floppy, stringResource(R.string.modem_log_anonymous_save)) { onAnonymous(item) }
                    if (!isLive) ActionRow(R.drawable.ic_delete, stringResource(R.string.modem_log_delete), destructive = true) { confirming = true }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun MoveSheet(
    entry: LogStore.Entry?,
    folders: List<String>,
    onDismiss: () -> Unit,
    onMove: (LogStore.Entry, String?) -> Unit,
    onNew: (LogStore.Entry) -> Unit,
) {
    val colors = appColors
    val shown = remember { mutableStateOf<LogStore.Entry?>(null) }
    entry?.let { shown.value = it }
    GlassModalSheet(entry != null, onDismiss, cornerRadius = 14.dp) {
        val item = shown.value ?: return@GlassModalSheet
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp)) {
            Text(stringResource(R.string.modem_log_move), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground)
            Text(item.name, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Hairline(colors.border)
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            PlaceRow(R.drawable.ic_file, stringResource(R.string.modem_log_no_folder), here = item.folder == null) { onMove(item, null) }
            for (folder in folders) PlaceRow(R.drawable.ic_folder, folder, here = folder.equals(item.folder, ignoreCase = true)) { onMove(item, folder) }
            PlaceRow(R.drawable.ic_plus, stringResource(R.string.modem_log_folder_new), here = false, accent = true) { onNew(item) }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun PlaceRow(icon: Int, title: String, here: Boolean, accent: Boolean = false, onClick: () -> Unit) {
    val colors = appColors
    val tint = if (accent) colors.primary else colors.foreground
    Row(
        Modifier.fillMaxWidth().pressable(onClick, enabled = !here, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 18.dp, top = 13.dp, bottom = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(icon, tint = tint, size = 18.dp)
        Text(title, style = AppType.smMedium, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (here) AppIcon(R.drawable.ic_check, tint = colors.primary, size = 18.dp)
    }
}

/** Deleting a folder keeps its logs; they move out of any folder. */
@Composable
private fun FolderActions(
    folder: String?,
    onDismiss: () -> Unit,
    recording: Boolean,
    onRename: (String) -> Unit,
    onFill: (String) -> Unit,
    onRecord: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
) {
    val colors = appColors
    val shown = remember { mutableStateOf<String?>(null) }
    folder?.let { shown.value = it }
    var confirming by remember(folder) { mutableStateOf(false) }
    GlassModalSheet(folder != null, onDismiss, cornerRadius = 14.dp) {
        val item = shown.value ?: return@GlassModalSheet
        Text(item, style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp))
        Hairline(colors.border)
        AnimatedContent(confirming, transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) using SizeTransform(clip = false) }, label = "folder-actions") { asking ->
            Column {
                if (asking) {
                    Text(stringResource(R.string.modem_log_folder_delete_confirm, item), style = AppType.sm, color = colors.foreground, modifier = Modifier.padding(16.dp))
                    Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppButton(stringResource(R.string.modem_log_cancel), { confirming = false }, kind = ButtonKind.OUTLINE, height = 38.dp)
                        AppButton(stringResource(R.string.modem_log_folder_delete), { onDelete(item) }, icon = R.drawable.ic_delete, height = 38.dp)
                    }
                } else {
                    ActionRow(R.drawable.ic_add_circle, stringResource(R.string.modem_log_folder_fill)) { onFill(item) }
                    if (recording) ActionRow(R.drawable.ic_stop_circle, stringResource(R.string.modem_log_folder_record_stop)) { onRecord(item, false) }
                    else ActionRow(R.drawable.ic_record, stringResource(R.string.modem_log_folder_record)) { onRecord(item, true) }
                    ActionRow(R.drawable.ic_edit, stringResource(R.string.modem_log_rename)) { onRename(item) }
                    ActionRow(R.drawable.ic_delete, stringResource(R.string.modem_log_folder_delete), destructive = true) { confirming = true }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun DiagRow(extension: String, progress: Float?, failure: String?, onExport: () -> Unit, onStop: () -> Unit) {
    val hint = when (extension) {
        com.efira.app.modem.log.DiagExport.MUXRAW -> R.string.modem_log_diag_hint_mtk
        com.efira.app.modem.log.DiagExport.SDMRAW -> R.string.modem_log_diag_hint_sdm
        else -> R.string.modem_log_diag_hint
    }
    JobRow(
        R.drawable.ic_upload, stringResource(R.string.modem_log_diag, extension), stringResource(hint), { stringResource(R.string.modem_log_diag_making, it) }, progress, failure,
        onStart = onExport, onStop = onStop,
    )
}

/**
 * A row whose work goes on in it: while [progress] (0–1) is there, [busy] with the percent and a bar take the place of the
 * [title] and the [hint].
 */
@Composable
private fun JobRow(
    icon: Int, title: String, hint: String, busy: @Composable (Int) -> String, progress: Float?, failure: String?, enabled: Boolean = true, onStart: () -> Unit, onStop: () -> Unit,
) {
    val colors = appColors
    val converting = progress != null
    Row(
        Modifier.fillMaxWidth().pressable(onStart, enabled = enabled && !converting, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(icon, tint = colors.foreground, size = 18.dp)
        Column(Modifier.weight(1f)) {
            AnimatedContent(converting, transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) using SizeTransform(clip = false) }, label = "job-row") { running ->
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    if (running) {
                        val shown by animateFloatAsState(progress ?: 1f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow), label = "job-progress")
                        Text(busy((shown * 100).toInt().coerceIn(0, 100)), style = AppType.smMedium.copy(fontFeatureSettings = "tnum"), color = colors.foreground)
                        // As tall as the hint line it replaces, so the row keeps its height.
                        Box(Modifier.fillMaxWidth().height(16.dp), contentAlignment = Alignment.CenterStart) {
                            Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(colors.border)) {
                                Box(Modifier.fillMaxWidth(shown.coerceIn(0.02f, 1f)).height(3.dp).background(colors.primary))
                            }
                        }
                    } else {
                        Text(title, style = AppType.smMedium, color = colors.foreground)
                        Text(hint, style = AppType.xs, color = colors.mutedForeground)
                    }
                }
            }
            AnimatedVisibility(
                failure != null && !converting,
                enter = expandVertically(tween(FOLD_MS, easing = FoldEase), expandFrom = Alignment.Top) + fadeIn(tween(FOLD_MS)),
                exit = shrinkVertically(tween(FOLD_MS, easing = FoldEase)) + fadeOut(tween(150)),
                label = "job-failure",
            ) {
                val said = remember { mutableStateOf("") }
                failure?.let { said.value = it }
                Text(said.value, style = AppType.xs, color = colors.destructive, modifier = Modifier.padding(top = 4.dp))
            }
        }
        AnimatedVisibility(
            converting,
            enter = androidx.compose.animation.expandHorizontally(tween(FOLD_MS, easing = FoldEase), expandFrom = Alignment.End) + fadeIn(tween(FOLD_MS)) + androidx.compose.animation.scaleIn(tween(FOLD_MS), initialScale = 0.8f),
            exit = androidx.compose.animation.shrinkHorizontally(tween(FOLD_MS, easing = FoldEase), shrinkTowards = Alignment.End) + fadeOut(tween(150)),
            label = "job-stop",
        ) {
            Box(Modifier.size(36.dp).pressable(onStop, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.modem_log_diag_stop))
            }
        }
    }
}

@Composable
private fun ActionRow(icon: Int, title: String, destructive: Boolean = false, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(onClick, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(icon, tint = if (destructive) colors.destructive else colors.foreground, size = 18.dp)
        Text(title, style = AppType.smMedium, color = if (destructive) colors.destructive else colors.foreground)
    }
}

/** Names a log or folder; when saving, the last used folder is preselected. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NameSheet(request: Naming?, folders: List<String>, lastFolder: String?, onDismiss: () -> Unit, onDone: (Naming, String, String?) -> Unit) {
    val colors = appColors
    val shown = remember { mutableStateOf<Naming?>(null) }
    request?.let { shown.value = it }
    var name by remember(request) { mutableStateOf(request?.initial.orEmpty()) }
    var into by remember(request) { mutableStateOf(lastFolder?.let { last -> folders.firstOrNull { it.equals(last, ignoreCase = true) } }) }
    GlassModalSheet(request != null, onDismiss, cornerRadius = 14.dp) {
        val item = shown.value ?: return@GlassModalSheet
        val title = when (item) {
            is Naming.Rename -> R.string.modem_log_rename_title
            is Naming.RenameFolder -> R.string.modem_log_folder_rename_title
            else -> R.string.modem_log_save_title
        }
        val saving = item is Naming.Save || item is Naming.SaveLive
        Text(stringResource(title), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp))
        Hairline(colors.border)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val placeholder = if (item is Naming.RenameFolder) R.string.modem_log_folder_name else R.string.modem_log_name
            val ready = LogStore.clean(name).isNotEmpty()
            AppTextField(
                name, { name = it }, stringResource(placeholder), Modifier.fillMaxWidth(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { if (ready) onDone(item, name, into.takeIf { saving }) }),
            )
            if (item is Naming.SaveLive && item.later) Text(stringResource(R.string.modem_log_save_hint), style = AppType.xs, color = colors.mutedForeground)
            if (saving && folders.isNotEmpty()) {
                Text(stringResource(R.string.modem_log_into), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 2.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FolderChip(into == null, stringResource(R.string.modem_log_no_folder), null) { into = null }
                    for (folder in folders) FolderChip(folder == into, folder, R.drawable.ic_folder) { into = folder }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppButton(stringResource(R.string.modem_log_cancel), onDismiss, kind = ButtonKind.OUTLINE, height = 38.dp)
                val done = when (item) {
                    is Naming.Rename, is Naming.RenameFolder -> R.string.modem_log_rename
                    else -> R.string.modem_log_save
                }
                AppButton(stringResource(done), { onDone(item, name, into.takeIf { saving }) }, enabled = ready, height = 38.dp)
            }
        }
        // Keeps the field and buttons above the keyboard.
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
    }
}

/** [entries] excludes the log being recorded; picked unsaved sessions are saved into the folder. */
@Composable
private fun FolderSheet(request: FolderEdit?, entries: List<LogStore.Entry>, onDismiss: () -> Unit, onDone: (FolderEdit, String, Boolean, List<LogStore.Entry>) -> Unit) {
    val colors = appColors
    val shown = remember { mutableStateOf<FolderEdit?>(null) }
    request?.let { shown.value = it }
    var name by remember(request) { mutableStateOf("") }
    var record by remember(request) { mutableStateOf(false) }
    var picked by remember(request) { mutableStateOf((request as? FolderEdit.New)?.picked.orEmpty()) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(request) {
        if (request !is FolderEdit.New) return@LaunchedEffect
        delay(250)
        runCatching { focus.requestFocus() }
    }
    GlassModalSheet(request != null, onDismiss, cornerRadius = 14.dp) {
        val item = shown.value ?: return@GlassModalSheet
        val target = (item as? FolderEdit.Fill)?.folder
        Text(
            if (target == null) stringResource(R.string.modem_log_folder_new) else stringResource(R.string.modem_log_folder_fill_title, target),
            style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
        )
        Hairline(colors.border)
        if (target == null) {
            AppTextField(
                name, { name = it }, stringResource(R.string.modem_log_folder_name), Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp).focusRequester(focus),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { focusManager.clearFocus() }),
            )
            SwitchRow(stringResource(R.string.modem_log_folder_record), stringResource(R.string.modem_log_folder_record_hint), record) { record = it }
        }
        val candidates = entries.filter { target == null || !it.folder.equals(target, ignoreCase = true) }
        if (target == null) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.modem_log_folder_fill), style = AppType.xs, color = colors.mutedForeground)
                AnimatedContent(picked.size, transitionSpec = { fadeIn(tween(FOLD_MS)) togetherWith fadeOut(tween(FOLD_MS)) }, label = "picked") { count ->
                    Text(if (count > 0) "  $count" else "", style = AppType.xs, color = colors.primary)
                }
            }
        } else {
            Spacer(Modifier.height(6.dp))
        }
        if (candidates.isEmpty()) {
            Text(stringResource(R.string.modem_log_pick_none), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        }
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(candidates, key = { it.key }) { entry ->
                PickRow(entry, entry.key in picked) { picked = if (entry.key in picked) picked - entry.key else picked + entry.key }
            }
        }
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppButton(stringResource(R.string.modem_log_cancel), onDismiss, kind = ButtonKind.OUTLINE, height = 38.dp)
            AppButton(
                stringResource(if (target == null) R.string.modem_log_folder_create else R.string.modem_log_move_button),
                { onDone(item, name, record, candidates.filter { it.key in picked }) },
                enabled = if (target == null) LogStore.clean(name).isNotEmpty() else picked.isNotEmpty(), height = 38.dp,
            )
        }
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
    }
}

@Composable
private fun PickRow(entry: LogStore.Entry, ticked: Boolean, onToggle: () -> Unit) {
    val colors = appColors
    val on by animateFloatAsState(if (ticked) 1f else 0f, tween(FOLD_MS), label = "log-pick")
    Row(
        Modifier.fillMaxWidth().pressable(onToggle, shape = RectangleShape, pressedScale = 1f).padding(start = 18.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        GlidingTickBox(on)
        Column(Modifier.weight(1f)) {
            Text(entry.name, style = AppType.smMedium, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val where = when {
                !entry.saved -> stringResource(R.string.modem_log_not_saved)
                entry.folder != null -> entry.folder
                else -> null
            }
            Text(listOfNotNull(where, entryMeta(entry)).joinToString(" · "), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun FolderChip(active: Boolean, label: String, icon: Int?, onClick: () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    val on by animateFloatAsState(if (active) 1f else 0f, tween(FOLD_MS), label = "folder-pick")
    Row(
        Modifier
            .background(lerp(colors.foreground.copy(alpha = if (colors.isDark) 0.07f else 0.045f), colors.primary.copy(alpha = 0.16f), on), shape)
            .border(1.dp, colors.primary.copy(alpha = 0.45f * on), shape)
            .pressable(onClick, shape = shape, pressedScale = 0.96f)
            .padding(start = if (icon != null) 8.dp else 10.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val ink = lerp(colors.mutedForeground, colors.foreground, on)
        if (icon != null) AppIcon(icon, tint = ink, size = 14.dp)
        Text(label, style = AppType.smMedium, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp))
    }
}

@Composable
private fun liveMeta(session: ModemSession, @Suppress("UNUSED_PARAMETER") revision: Long): String {
    val parts = listOfNotNull(
        whenRan(session.firstAt, null),
        span(session.lastAt - session.firstAt),
        sizeText(session.bytesOnDisk),
    )
    return parts.joinToString(" · ")
}

internal fun replayClock(at: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(at))

/** [to] null: the log is still being recorded. */
@Composable
private fun whenRan(from: Long, to: Long?): String {
    val clock = SimpleDateFormat("HH:mm", Locale.US)
    val start = clock.format(Date(from))
    if (to == null) return "${day(from)} · $start–${stringResource(R.string.modem_log_now)}"
    val end = clock.format(Date(to))
    return when {
        day(from) != day(to) -> "${day(from)} $start – ${day(to)} $end"
        start == end -> "${day(from)} · $start"
        else -> "${day(from)} · $start–$end"
    }
}

private fun day(at: Long): String {
    val calendar = Calendar.getInstance()
    val year = calendar.get(Calendar.YEAR)
    calendar.timeInMillis = at
    return SimpleDateFormat(if (calendar.get(Calendar.YEAR) == year) "dd.MM" else "dd.MM.yyyy", Locale.US).format(Date(at))
}

/** Duration with units, so it isn't read as a time of day; beyond a day in days and hours. */
@Composable
private fun span(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    val days = (seconds / 86_400).toInt()
    val hours = (seconds / 3600).toInt()
    val minutes = (seconds / 60 % 60).toInt()
    val rest = (seconds % 60).toInt()
    return when {
        days > 0 && hours % 24 > 0 -> stringResource(R.string.modem_log_days_hours, days, hours % 24)
        days > 0 -> stringResource(R.string.modem_log_days, days)
        hours > 0 && minutes > 0 -> stringResource(R.string.modem_log_hours_minutes, hours, minutes)
        hours > 0 -> stringResource(R.string.modem_log_hours, hours)
        minutes >= 10 -> stringResource(R.string.modem_log_minutes, minutes)
        minutes > 0 -> stringResource(R.string.modem_log_minutes_seconds, minutes, rest)
        else -> stringResource(R.string.modem_log_seconds, rest)
    }
}

internal fun duration(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    val hours = seconds / 3600
    val minutes = seconds / 60 % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds % 60) else "%d:%02d".format(minutes, seconds % 60)
}

/** Binary units; one decimal under 100, the next unit from 1000. */
@Composable
internal fun sizeText(bytes: Long): String {
    fun shown(value: Double) = NumberFormat.getNumberInstance().apply {
        maximumFractionDigits = if (value < 99.95) 1 else 0
        isGroupingUsed = false
    }.format(value)
    val kb = bytes / 1024.0
    val mb = kb / 1024
    return when {
        bytes < 1024 -> stringResource(R.string.modem_log_kb, "<1")
        kb < 999.5 -> stringResource(R.string.modem_log_kb, shown(kb))
        mb < 999.5 -> stringResource(R.string.modem_log_mb, shown(mb))
        else -> stringResource(R.string.modem_log_gb, shown(mb / 1024))
    }
}

/** Widest a transport button gets, touch area included: at 412 dp three of them still leave a gap before the close button. */
private val TRANSPORT_WIDTH = 58.dp

private const val REPEAT_AFTER_MS = 400L
private const val REPEAT_FIRST_MS = 160L
private const val REPEAT_FASTEST_MS = 40L
