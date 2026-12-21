package com.efira.app.ui.modem

import androidx.compose.foundation.border
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import kotlinx.coroutines.delay
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import kotlin.math.roundToInt
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.efira.app.ui.components.pressTint
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.draw.drawBehind
import com.efira.app.R
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.coversFade
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * Title bar of a modem section with the SIM switch. Buttons that come and go go into [leading], before the switch, so
 * the switch does not move when they do; steady ones go into [buttons].
 */
@Composable
internal fun ModemTitleBar(
    title: AnnotatedString,
    line: String,
    sims: List<ResolvedSim>,
    /** Slot (from 0) of the picked SIM; the switch moves at once, the page follows through [SimFade]. */
    picked: Int,
    onSim: (Int) -> Unit,
    /** False for content that is not per SIM. */
    simSwitch: Boolean = true,
    leading: @Composable RowScope.() -> Unit = {},
    buttons: @Composable RowScope.() -> Unit = {},
) {
    val colors = appColors
    val fade = LocalSimFade.current
    Row(Modifier.fillMaxWidth().padding(TitleBarPadding), verticalAlignment = Alignment.CenterVertically) {
        TitleLines(
            { Text(title, style = AppType.xxl, color = colors.foreground, maxLines = 1) },
            { Text(line, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            Modifier.weight(1f).then(fade?.title ?: Modifier),
        )
        leading()
        AnimatedVisibility(simSwitch, enter = fadeIn(tween(200)) + expandHorizontally(tween(200)), exit = fadeOut(tween(150)) + shrinkHorizontally(tween(200))) {
            SimSwitch(sims, picked, onSim, Modifier.padding(start = 6.dp, end = 6.dp))
        }
        buttons()
    }
}

/**
 * Small top padding because the title's 32 sp line already has ~7 dp above its capitals; the bottom leaves 11 dp
 * between the subtitle's letters and the page.
 */
internal val TitleBarPadding = PaddingValues(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 7.dp)

/**
 * A [AppType.xxl] title and its subtitle, placed by baseline [TITLE_LINE_STEP] apart instead of by their line boxes,
 * which leave too much room. The title's baseline is measured from its style, not the title itself, so the subtitle
 * stays put while the title animates in or out.
 */
@Composable
internal fun TitleLines(title: @Composable () -> Unit, line: @Composable () -> Unit, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val titleBaseline = remember(measurer) { measurer.measure("A", AppType.xxl).firstBaseline }
    Layout({ title(); line() }, modifier) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val top = measurables[0].measure(loose)
        val under = measurables[1].measure(loose)
        val underBaseline = under[FirstBaseline].takeIf { it != AlignmentLine.Unspecified } ?: under.height
        val y = (titleBaseline + TITLE_LINE_STEP.toPx()).roundToInt() - underBaseline
        layout(constraints.constrainWidth(maxOf(top.width, under.width)), constraints.constrainHeight(maxOf(top.height, y + under.height))) {
            top.place(0, 0)
            under.place(0, y)
        }
    }
}

/** Baseline to baseline: the subtitle's cap height (12 sp × 0.705) plus as much again as the gap. */
private val TITLE_LINE_STEP = 17.sp

/**
 * A title's subtitle: [text], shortened when the line is full, then [voice] (VoLTE, VoNR…) whole. The voice part
 * fades in and out of its place and its width eases, so the line does not jump when the registration changes.
 */
@Composable
internal fun SubtitleWithVoice(text: String, voice: String?, style: androidx.compose.ui.text.TextStyle, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Row(modifier) {
        Text(text, Modifier.weight(1f, fill = false), style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        androidx.compose.animation.AnimatedContent(
            voice,
            transitionSpec = {
                (fadeIn(tween(VOICE_IN_MS, delayMillis = VOICE_OUT_MS / 2)) togetherWith fadeOut(tween(VOICE_OUT_MS)))
                    .using(androidx.compose.animation.SizeTransform(clip = true) { _, _ -> tween(VOICE_SIZE_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing) })
            },
            label = "title-voice",
        ) { shown ->
            if (shown != null) Text(if (text.isEmpty()) shown else " · $shown", style = style, color = color, maxLines = 1)
        }
    }
}

/**
 * A satellite before a title's network type while the SIM is served from one ([com.efira.app.modem.Satellite]). It fades
 * in as its room opens, so the type moves over rather than jumps. [size] follows the title's font: 21 dp beside the
 * page's 24 sp, 14 dp beside the map's 16 sp, so the head's morph between them scales both alike.
 */
@Composable
internal fun RowScope.SatelliteMark(shown: Boolean, size: androidx.compose.ui.unit.Dp) {
    AnimatedVisibility(
        shown,
        enter = fadeIn(tween(VOICE_IN_MS, delayMillis = VOICE_OUT_MS / 2)) +
            expandHorizontally(tween(VOICE_SIZE_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing), expandFrom = Alignment.Start),
        exit = fadeOut(tween(VOICE_OUT_MS)) +
            shrinkHorizontally(tween(VOICE_SIZE_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing), shrinkTowards = Alignment.Start),
    ) {
        AppIcon(
            R.drawable.ic_satellite_network, Modifier.padding(end = size * 0.3f), tint = appColors.foreground, size = size,
            description = androidx.compose.ui.res.stringResource(R.string.modem_satellite),
        )
    }
}

/** The voice part's fade in and out and its width change, ms. */
private const val VOICE_IN_MS = 200
private const val VOICE_OUT_MS = 140
private const val VOICE_SIZE_MS = 240

/**
 * SIM switch with a glass lens ([GlassLens]). [picked] and [onSim] are slots; a picked SIM missing from [sims] shows
 * the first one. Hidden for fewer than two SIMs; a turned-off SIM counts and opens its menu on tap. The data SIM gets
 * mobile data arrows: the phone's on the live page, the log's on a held one ([LocalLoggedDataSim]).
 */
@Composable
internal fun SimSwitch(sims: List<ResolvedSim>, picked: Int, onSim: (Int) -> Unit, modifier: Modifier = Modifier) {
    // Keyed by slots only, so a new reading of the same SIMs does not recompose the switch.
    val read = sims.map { it.sim.slot }
    SimSlotSwitch(remember(read) { read }, picked, onSim, modifier)
}

/** [SimSwitch] by the slots read; [icon] false leaves out the SIM icon (28 dp) where the row is short of room. */
@Composable
internal fun SimSlotSwitch(read: List<Int>, picked: Int, onSim: (Int) -> Unit, modifier: Modifier = Modifier, icon: Boolean = true) {
    if (read.isEmpty()) return
    val colors = appColors
    val host = LocalSimMenu.current
    val off = host?.phone?.list.orEmpty().filter { phone -> !phone.enabled && phone.slot !in read }.map { it.slot }
    val slots = (read + off).distinct().sorted()
    if (slots.size < 2) return
    val shown = if (picked in read) picked else read.first()
    val logged = LocalLoggedDataSim.current
    val data = if (logged != null) logged.slot.takeIf { it >= 0 } else host?.phone?.list?.firstOrNull { it.data && it.dataOn }?.slot
    // Each SIM's arrow visibility (0…1); a replayed log moves them as mobile data moved.
    val carry = slots.associateWith { slot -> key(slot) { animateFloatAsState(if (slot == data) 1f else 0f, tween(ARROWS_MS), label = "sim-data").value } }
    // Switch bounds for the menu; read only on press, so kept out of composition state.
    val bounds = remember { arrayOf(Rect.Zero) }
    val lens = rememberGlassLens()
    Row(
        modifier.height(32.dp)
            .onGloballyPositioned { bounds[0] = it.boundsInRoot() }
            .lensBar(lens)
            .background(colors.foreground.copy(alpha = 0.08f), CircleShape)
            .padding(start = if (icon) 0.dp else 3.dp, top = 3.dp, bottom = 3.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon) AppIcon(R.drawable.ic_sim, tint = colors.mutedForeground, size = 15.dp, modifier = Modifier.padding(start = 8.dp, end = 8.dp))
        // The lens moves first and the page switches after SIM_SLIDE_MS: composing the other SIM's page would stall
        // the slide halfway. Cleared once the SIM is shown, or after SIM_SETTLE_MS.
        var leading by remember { mutableStateOf<Int?>(null) }
        val pick by rememberUpdatedState(onSim)
        val lead = leading
        LaunchedEffect(lead) {
            if (lead == null) return@LaunchedEffect
            delay(SIM_SLIDE_MS)
            pick(lead)
            delay(SIM_SETTLE_MS)
            leading = null
        }
        LaunchedEffect(shown) { if (leading == shown) leading = null }
        val looked = lead ?: shown
        SideEffect {
            lens.stops = slots
            lens.take(looked)
        }
        fun take(slot: Int) {
            when {
                slot in off -> host?.open?.invoke(slot, bounds[0])
                slot != looked -> leading = slot
            }
        }
        val menu: ((Any) -> Unit)? = host?.let { { key -> it.open(key as Int, bounds[0]) } }
        val quiet = colors.foreground.copy(alpha = 0.26f)
        val crossed = colors.foreground.copy(alpha = 0.4f)
        val arrows = iconPaths(R.drawable.ic_mobile_data)
        Box(Modifier.lensRow(lens).lensDrag(lens, yields = true, goesTo = { it !in off }, onLong = menu) { key, _ -> take(key as Int) }.background(colors.background, CircleShape)) {
            // Touch goes to lensDrag; clicks here come from a keyboard or a screen reader.
            Row {
                for (slot in slots) {
                    val turnedOff = slot in off
                    val shown = carry[slot] ?: 0f
                    val ink = if (turnedOff) crossed else quiet
                    Row(
                        Modifier.height(SIM_PILL)
                            .lensStop(lens, slot)
                            .clip(CircleShape)
                            .combinedClickable(remember { MutableInteractionSource() }, pressTint(), role = Role.Button, onLongClick = menu?.let { { it(slot) } }) { take(slot) }
                            .padding(horizontal = 11.dp - 2.dp * shown),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            (slot + 1).toString(), style = AppType.xsSemibold, color = ink,
                            textDecoration = if (turnedOff) TextDecoration.LineThrough else null,
                            modifier = Modifier.semantics { contentDescription = "SIM ${slot + 1}" },
                        )
                        // The space grows as they fade in; the arrows are drawn full size, left-aligned.
                        if (shown > 0f) {
                            Spacer(
                                Modifier.padding(start = ARROWS_GAP * shown).size(ARROWS_WIDTH * shown, ARROWS_HEIGHT).drawBehind {
                                    val whole = Size(ARROWS_WIDTH.toPx(), size.height)
                                    arrows.draw(this, Offset(whole.width / 2, center.y), whole, ink.copy(alpha = ink.alpha * shown))
                                },
                            )
                        }
                    }
                }
            }
            val measurer = rememberTextMeasurer()
            val numbers = slots.associateWith { slot ->
                remember(measurer, slot, slot in off) {
                    measurer.measure((slot + 1).toString(), AppType.xsSemibold.copy(textDecoration = if (slot in off) TextDecoration.LineThrough else null))
                }
            }
            GlassLensLayer(lens, SIM_PILL, 12.dp, Modifier.matchParentSize()) { key, at, zoom ->
                val number = numbers[key as Int] ?: return@GlassLensLayer
                val shown = carry[key] ?: 0f
                val wide = (number.size.width + (ARROWS_GAP + ARROWS_WIDTH).toPx() * shown) * zoom
                withTransform({
                    translate(at.x - wide / 2, at.y - number.size.height * zoom / 2)
                    scale(zoom, zoom, Offset.Zero)
                }) { drawText(number, colors.lensInk) }
                if (shown > 0f) {
                    val arrow = Size(ARROWS_WIDTH.toPx(), ARROWS_HEIGHT.toPx())
                    arrows.draw(this, Offset(at.x + (wide - arrow.width * zoom) / 2, at.y), arrow, colors.lensInk.copy(alpha = colors.lensInk.alpha * shown), zoom)
                }
            }
        }
    }
}

/**
 * The data SIM at the moment a held page shows, from its log. [slot] -1 means none or unknown; then no SIM is marked
 * rather than the phone's current one. Null on the live page.
 */
internal class LoggedDataSim(val slot: Int)

internal val LocalLoggedDataSim = compositionLocalOf<LoggedDataSim?> { null }

/** Mobile data arrows: appear, disappear or move to the other SIM. */
private const val ARROWS_MS = 220

/** Lens travel time before the page switches SIM. */
private const val SIM_SLIDE_MS = 260L
private const val SIM_SETTLE_MS = 600L

/** Slot number height; then the arrows' gap and size. */
private val SIM_PILL = 26.dp
private val ARROWS_GAP = 2.dp
private val ARROWS_WIDTH = 7.dp
private val ARROWS_HEIGHT = 10.dp

/** Single-choice pill, tinted when [selected]. No tick: a tick (ToggleChip) means multiple choice. */
@Composable
internal fun ChoicePill(selected: Boolean, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    Box(
        modifier
            .height(30.dp)
            .then(
                if (selected) {
                    Modifier.background(colors.primary.copy(alpha = if (colors.isDark) 0.16f else 0.1f), CircleShape)
                        .border(1.dp, colors.primary.copy(alpha = if (colors.isDark) 0.5f else 0.45f), CircleShape)
                } else {
                    Modifier.border(1.dp, colors.border, CircleShape)
                },
            )
            .pressable(onClick, shape = CircleShape, pressedScale = 0.96f)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = AppType.xsMedium, color = if (selected) colors.foreground else colors.mutedForeground, maxLines = 1)
    }
}

/** Round title bar button; [active] fills it with the same 160 ms fade as [HoldLockButton]. */
@Composable
internal fun TitleBarButton(
    icon: Int, description: String, onClick: () -> Unit, active: Boolean = false, tint: androidx.compose.ui.graphics.Color? = null,
    size: androidx.compose.ui.unit.Dp = 40.dp,
) {
    val colors = appColors
    val fill by animateFloatAsState(if (active) 1f else 0f, tween(160, easing = LinearOutSlowInEasing), label = "title-button-fill")
    Box(
        // When filled, the button and its touch area shrink by 2 dp per side.
        Modifier.size(size).padding(if (active) 2.dp else 0.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f)
            .drawBehind { if (fill > 0f) drawCircle(colors.primary, (size / 2 - 2.dp).toPx(), alpha = fill) },
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(icon, tint = tint ?: androidx.compose.ui.graphics.lerp(colors.foreground, colors.onPrimary, fill), size = 20.dp, description = description)
    }
}

/**
 * SIM change transition: the old content sinks [shift] px and fades out, the SIM changes while invisible, and the new
 * content rises back. Values are read in the graphics layer, so frames do not recompose. Titles only fade; moving,
 * they would cross the panel below.
 */
@Stable
internal class SimFade(private val shift: Float) {
    private val alpha = Animatable(1f)
    private val travel = Animatable(0f)

    val content: Modifier = Modifier.graphicsLayer {
        this.alpha = this@SimFade.alpha.value
        translationY = travel.value * shift
    }.coversFade { alpha.value }

    val title: Modifier = Modifier.graphicsLayer { this.alpha = this@SimFade.alpha.value }

    /** Fades out (from wherever a previous swap left it), calls [change], fades in. */
    suspend fun swap(change: () -> Unit) {
        coroutineScope {
            launch { alpha.animateTo(0f, tween(SIM_OUT_MS, easing = FastOutLinearInEasing)) }
            launch { travel.animateTo(1f, tween(SIM_OUT_MS, easing = FastOutLinearInEasing)) }
        }
        change()
        coroutineScope {
            launch { alpha.animateTo(1f, tween(SIM_IN_MS, easing = LinearOutSlowInEasing)) }
            launch { travel.animateTo(0f, tween(SIM_IN_MS, easing = LinearOutSlowInEasing)) }
        }
    }
}

/** The modem page's [SimFade]; null outside the modem page. */
internal val LocalSimFade = staticCompositionLocalOf<SimFade?> { null }

private const val SIM_OUT_MS = 100
private const val SIM_IN_MS = 170

/** Subtitle for a SIM: the operator's name, else the carrier name the SIM reports. */
internal fun simLine(sim: ResolvedSim?): String =
    sim?.let { it.operator?.title ?: it.sim.carrier.ifEmpty { null } }.orEmpty()

/** A SIM the reading has nothing of (Forcing keeps one with a forcing): no network, no cells, no subscription id. */
internal fun unreadSim(slot: Int): ResolvedSim = ResolvedSim(
    SimRadio(android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID, slot, "", NetworkMode.NONE, emptyList()),
    operator = null, primary = null, secondary = emptyList(), neighbours = emptyList(),
)
