package com.efira.app.ui.modem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import com.efira.app.ui.settings.Text
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.TextMeasurer
import com.efira.app.core.NamesSide
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.util.Locale

/** Default name column width. A matrix row is a name at the left, then one cell per column (a carrier, an antenna). */
internal val LABEL_WIDTH = 92.dp

/** Gap between a name and its cells on top of the cells' own gap: 10 dp in total. */
private val LABEL_GAP = 4.dp

/**
 * A card's name column: its width (for the text; [LABEL_GAP] follows) and side. Defaults to [LABEL_WIDTH] against the
 * cells; a page may set its own (rememberMatrixNames). On modem pages [fit] may move the names left with a narrowed
 * column ([MatrixNamesPage]); a page's own width keeps the fit.
 */
@Immutable
internal class MatrixNames(val width: Dp, val start: Boolean, val fit: NameFit? = null)

/**
 * A page's names when they may move to the card's left edge to free room for values: [progress] (0 by the values, 1 at
 * the left) and the column width there, i.e. the widest name on one line or, for a name allowed two lines (wider on one
 * than the current column), the wider of its two broken lines. Names report as they come and go ([add], [remove]); the
 * column follows in the same frame, laid out after them.
 */
@Stable
internal class NameFit(private val measurer: TextMeasurer) {
    var progress: State<Float> = mutableFloatStateOf(0f)
    var left by mutableStateOf(false)
    private val needs = HashMap<Int, Int>()
    private var widest by mutableIntStateOf(0)

    /** [label]'s width need, px; [cap] is the current column width (a name breaks into two lines only beyond it). */
    fun need(label: String, lines: Int, cap: Int): Int {
        fun width(text: String) = measurer.measure(text, AppType.xs, maxLines = 1, softWrap = false).size.width + NAME_SLACK
        val whole = width(label)
        val words = label.split(' ')
        if (lines < 2 || whole <= cap || words.size < 2) return whole
        return (1 until words.size).minOf { cut -> maxOf(width(words.take(cut).joinToString(" ")), width(words.drop(cut).joinToString(" "))) }
    }

    fun add(px: Int) {
        needs[px] = (needs[px] ?: 0) + 1
        widest = needs.keys.max()
    }

    fun remove(px: Int) {
        val count = needs[px] ?: return
        if (count > 1) needs[px] = count - 1 else needs.remove(px)
        widest = needs.keys.maxOrNull() ?: 0
    }

    /** Column width, px: [base] by the values, the widest name (never wider) at the left, interpolated in between. */
    fun column(base: Int): Int {
        val narrow = widest.takeIf { it > 0 }?.coerceAtMost(base) ?: base
        return (base + (narrow - base) * progress.value).roundToInt()
    }
}

/** Extra px over a name's measured width, so its last letter is never clipped. */
private const val NAME_SLACK = 2

/** Duration of the names' move to the left or back, ms. */
private const val NAMES_MOVE_MS = 240

/**
 * A modem page whose names sit by their values or at the card's left edge, as configured; switching animates the
 * value columns' widths with them.
 */
@Composable
internal fun MatrixNamesPage(content: @Composable () -> Unit) {
    val left = LocalNamesSide.current == NamesSide.LEFT
    val measurer = rememberTextMeasurer()
    val fit = remember(measurer) { NameFit(measurer) }
    fit.progress = animateFloatAsState(if (left) 1f else 0f, tween(NAMES_MOVE_MS, easing = FastOutSlowInEasing), label = "names side")
    fit.left = left
    val names = remember(fit) { MatrixNames(LABEL_WIDTH, start = false, fit = fit) }
    CompositionLocalProvider(LocalMatrixNames provides names, content = content)
}

internal val LocalMatrixNames = staticCompositionLocalOf { MatrixNames(LABEL_WIDTH, start = false) }

/** Names at the left, as wide as the widest of [labels] on one line; the cells get the rest. */
@Composable
internal fun rememberMatrixNames(labels: List<String>): MatrixNames {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(labels, density) {
        MatrixNames(with(density) { (labels.maxOf { measurer.measure(it, AppType.xs).size.width } + 2).toDp() }, start = true)
    }
}

/** Vertical padding of a page row ([MatrixLine], [MatrixPairs], [MatrixStack]): a bar row is 30 dp in total. */
internal val ROW_AIR = 4.dp

/** The same for dense rows: 24 dp per row, 2 dp between two bars; bars keep the serving panel's height. */
internal val DENSE_ROW_AIR = 1.dp

/** The current row padding; animates between the two when dense rows are toggled (ModemSized). */
internal val LocalRowAir = staticCompositionLocalOf<State<Dp>> { mutableStateOf(ROW_AIR) }

/**
 * Space under a card's last row, its own padding included: [CARD_FOOT] in total, so a bottom row of bars stays clear
 * of the card edge with dense rows too (the titles' 8 dp do the same at the top).
 */
internal val CARD_FOOT = 6.dp

/**
 * The card foot on modem pages ([com.efira.app.ui.settings.LocalCardFoot]): [CARD_FOOT] minus the row padding [air]
 * already adds.
 */
internal fun Modifier.cardFoot(air: State<Dp>): Modifier = this then CardFootElement(air)

private data class CardFootElement(val air: State<Dp>) : ModifierNodeElement<CardFootNode>() {
    override fun create() = CardFootNode(air)

    override fun update(node: CardFootNode) {
        if (node.air === air) return
        node.air = air
        node.invalidateMeasurement()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "cardFoot"
    }
}

private class CardFootNode(var air: State<Dp>) : Modifier.Node(), LayoutModifierNode {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val foot = (CARD_FOOT - air.value).coerceAtLeast(0.dp).roundToPx()
        val placeable = measurable.measure(constraints.offset(vertical = -foot))
        return layout(placeable.width, placeable.height + foot) { placeable.place(0, 0) }
    }
}

/**
 * Row padding above and below, reading [air] at layout, so toggling dense rows moves every row in the same frame
 * without recomposing the page.
 */
internal fun Modifier.rowAir(air: State<Dp>): Modifier = this then RowAirElement(air)

/**
 * [rowAir] as its own node, equal to the previous one while [air] is the same: a new lambda per call would make a
 * changed modifier on every reading, forcing a re-measure.
 */
private data class RowAirElement(val air: State<Dp>) : ModifierNodeElement<RowAirNode>() {
    override fun create() = RowAirNode(air)

    override fun update(node: RowAirNode) {
        if (node.air === air) return
        node.air = air
        node.invalidateMeasurement()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "rowAir"
    }
}

private class RowAirNode(var air: State<Dp>) : Modifier.Node(), LayoutModifierNode {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val pad = air.value.roundToPx()
        val placeable = measurable.measure(constraints.offset(vertical = -2 * pad))
        return layout(placeable.width, placeable.height + 2 * pad) { placeable.place(0, pad) }
    }
}

/** Matrix value text size: the table's 15 sp, smaller where many columns share a line. */
internal val LocalMatrixValueSize = staticCompositionLocalOf { 15.sp }

/**
 * The name column: the names' text width plus [LABEL_GAP]. On pages whose names may move left, as narrow as that has
 * made it; a name narrower than its column ([fill] off) moves from the values' side to the left with it.
 */
@Composable
private fun nameColumn(fill: Boolean = true): Modifier {
    val names = LocalMatrixNames.current
    val fit = names.fit ?: return Modifier.width(names.width + LABEL_GAP).padding(end = LABEL_GAP)
    return Modifier.layout { measurable, constraints ->
        val column = fit.column(names.width.roundToPx())
        val placeable = measurable.measure(constraints.copy(minWidth = if (fill) column else 0, maxWidth = column))
        val x = if (names.start) 0 else ((column - placeable.width) * (1f - fit.progress.value)).roundToInt()
        layout(column + LABEL_GAP.roundToPx(), placeable.height) { placeable.place(x, 0) }
    }
}

@Composable
private fun nameAlign(): TextAlign = LocalMatrixNames.current.let { if (it.start || it.fit?.left == true) TextAlign.Start else TextAlign.End }

/** Reports a page name's width need ([NameFit]) while it is shown. */
@Composable
private fun NeedsRoom(label: String, lines: Int) {
    val names = LocalMatrixNames.current
    val fit = names.fit ?: return
    val cap = with(LocalDensity.current) { names.width.roundToPx() }
    val need = remember(fit, label, lines, cap) { fit.need(label, lines, cap) }
    DisposableEffect(fit, need) {
        fit.add(need)
        onDispose { fit.remove(need) }
    }
}

@Composable
private fun MatrixName(label: String, color: Color, lines: Int) {
    NeedsRoom(label, lines)
    Text(label, style = AppType.xs, color = color, textAlign = nameAlign(), maxLines = lines, modifier = nameColumn(fill = false))
}

/**
 * Column headers over a matrix; without [named] the columns take the full width (no name column). [weights]: the
 * columns' width shares where uneven (matching the [MatrixLine]s below).
 */
@Composable
internal fun MatrixTitles(
    titles: List<String>, label: String? = null, labelColor: Color? = null, named: Boolean = true, weights: List<Float>? = null,
    lead: (@Composable () -> Unit)? = null,
) {
    // Closer to the values below than to the line above: a title belongs to what follows.
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (lead != null) {
            Box(nameColumn()) { lead() }
        } else if (label != null) {
            NeedsRoom(label, 1)
            Text(label, style = AppType.xs, color = labelColor ?: appColors.mutedForeground, textAlign = TextAlign.Start, maxLines = 1, modifier = nameColumn())
        } else if (named) {
            Spacer(nameColumn())
        }
        titles.forEachIndexed { index, title ->
            Text(title, style = AppType.xs.copy(fontWeight = FontWeight(500)), color = appColors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weights?.getOrNull(index) ?: 1f))
        }
    }
}

/**
 * A name and its cells, one per column; a long name may take [labelLines] lines. A null [label]: the cells take the
 * full width. [weights]: the columns' width shares where uneven.
 */
@Composable
internal fun MatrixLine(label: String?, columns: Int, labelColor: Color? = null, labelLines: Int = 1, weights: List<Float>? = null, cell: @Composable (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().rowAir(LocalRowAir.current).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label != null) MatrixName(label, labelColor ?: appColors.mutedForeground, labelLines)
        for (column in 0 until columns) Column(Modifier.weight(weights?.getOrNull(column) ?: 1f), horizontalAlignment = Alignment.CenterHorizontally) { cell(column) }
    }
}

/**
 * Fits many carriers two per column, stacked ("PCC/SCC1", "SCC 2/3"), with the label once at the left. [cell] gets the
 * item index; a column with one item leaves its second line empty. Extra [columns] stay empty, so a short block is as
 * wide as a full one. With [firstAlone] the first item has the first column alone and the rest pair up after it
 * ("PCC", "SCC 1/2"), for odd counts.
 */
@Composable
internal fun MatrixPairs(label: String, count: Int, columns: Int = (count + 1) / 2, firstAlone: Boolean = false, cell: @Composable (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).rowAir(LocalRowAir.current).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Two lines tall, so a long name may take two lines too.
        MatrixName(label, appColors.mutedForeground, 2)
        for (column in 0 until columns) {
            // A carrier alone in its column (the last of an odd count) is centred between the pairs' two lines.
            Column(
                Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
            ) {
                val items = if (!firstAlone) listOf(column * 2, column * 2 + 1) else if (column == 0) listOf(0) else listOf(column * 2 - 1, column * 2)
                for (item in items) if (item < count) cell(item)
            }
        }
    }
}

/**
 * The faint divider between a card's parts and rows, and a chart's grid line. The border keeps its own alpha:
 * copy(alpha = 0.6f) would turn the dark theme's 10 % white into a bright 60 %.
 */
@Composable
internal fun partLineColor(): Color {
    val colors = appColors
    return colors.border.copy(alpha = colors.border.alpha * if (colors.isDark) 1f else 0.6f)
}

@Composable
internal fun PartLine() = Hairline(partLineColor())

@Composable
internal fun TitleChip(text: String, tint: Color) {
    Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), contentAlignment = Alignment.Center) { Chip(text, tint) }
}

@Composable
internal fun Chip(text: String, tint: Color) {
    Box(Modifier.height(22.dp).background(tint.copy(alpha = 0.14f), CircleShape).padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
        Text(text, style = AppType.px11.copy(fontWeight = FontWeight(600)), color = tint, maxLines = 1)
    }
}

/**
 * A name, one value in the first column, and in the second a stacked value for each of [count] items (Dual
 * Connectivity: the LTE anchor beside every NR SCG carrier). A single item stands alone.
 */
@Composable
internal fun MatrixStack(label: String, count: Int, first: @Composable () -> Unit, item: @Composable (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).rowAir(LocalRowAir.current).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MatrixName(label, appColors.mutedForeground, 2)
        Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) { first() }
        Column(
            Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        ) { repeat(count) { item(it) } }
    }
}

@Composable
internal fun Section(text: String) {
    Text(text, style = AppType.px11.copy(fontWeight = FontWeight(700)), color = appColors.foreground.copy(alpha = 0.7f), modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 2.dp))
}

@Composable
internal fun Plain(text: String?, color: Color? = null) {
    Text(text ?: "–", style = TableNumber.copy(fontSize = LocalMatrixValueSize.current), color = if (text != null) color ?: ModemInk.value else appColors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.fillMaxWidth().height(22.dp))
}

/** [Plain] for a value that may not fit its column (two codewords' modulations): set smaller, never clipped. */
@Composable
internal fun FitPlain(text: String?, color: Color? = null) {
    FitText(
        text ?: "–", TableNumber.copy(fontSize = LocalMatrixValueSize.current), if (text != null) color ?: ModemInk.value else appColors.mutedForeground,
        Modifier.fillMaxWidth().height(22.dp), TextAlign.Center,
    )
}

/** A value with differently styled parts (a quieter tail). */
@Composable
internal fun Plain(text: AnnotatedString, color: Color? = null) {
    Text(text, style = TableNumber.copy(fontSize = LocalMatrixValueSize.current), color = color ?: ModemInk.value, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.fillMaxWidth().height(22.dp))
}

/** A percentage as a bar: a modulation's or rank's share of the traffic. */
@Composable
internal fun Share(percent: Double?) {
    AmountBar(percent, 100.0, percent?.let { "${trim(it)} %" })
}

/** A throughput figure; a dash where nothing was measured ([mbps] null), with the unit kept in place. */
@Composable
internal fun Total(label: String, mbps: Double?, modifier: Modifier = Modifier) {
    val colors = appColors
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = AppType.px11, color = colors.mutedForeground)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(mbps?.let(::rate) ?: "–", style = AppType.xl.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight(600)), color = ModemInk.value)
            Text("Mbps", style = AppType.px11, color = colors.mutedForeground, modifier = Modifier.padding(bottom = 4.dp))
        }
    }
}

@Composable
internal fun Hint(text: String, error: Boolean = false) {
    Text(text, style = AppType.xs, color = if (error) appColors.destructive else appColors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp))
}

/** A frequency to 0.1 MHz with a decimal comma: "2630,0". */
internal fun mhzTenths(value: Double): String = String.format(Locale.US, "%.1f", value).replace('.', ',')

internal fun trim(value: Double): String = (if (value % 1.0 == 0.0) value.toLong().toString() else String.format(Locale.US, "%.1f", value)).replace('-', '−')

/**
 * A window's mean of a whole quantity (resource blocks per grant, MCS and CQI indices), rounded to the nearest whole
 * number: its fraction comes only from averaging hundreds of grants or reports.
 */
internal fun whole(value: Double): String = Math.round(value).toString().replace('-', '−')

/** A rate in Mbps, always with two decimals so a page's numbers align ("0.00", "149.10"). */
internal fun rate(mbps: Double): String = String.format(Locale.US, "%.2f", mbps)

/**
 * [share] for a carrier's current row: 0 rather than a dash when counts exist but are all 0 (an empty window, the
 * carrier held: [com.efira.app.modem.withHeld]). Averages over readings use [share], where an empty window weighs
 * nothing.
 */
internal fun shareNow(counts: List<Long>?, vararg index: Int): Double? =
    share(counts, *index) ?: 0.0.takeIf { counts != null && counts.isNotEmpty() }

/** The share of [index] among [counts], %; null while nothing was counted. */
internal fun share(counts: List<Long>?, vararg index: Int): Double? {
    val total = counts?.sum() ?: return null
    if (total <= 0) return null
    return 100.0 * index.sumOf { counts.getOrElse(it) { 0 } } / total
}
