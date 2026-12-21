package com.efira.app.ui.modem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import com.efira.app.core.CaLayout
import com.efira.app.ui.theme.appColors

/** Schematic of the LTE CA Matrix DL with seven carriers in [layout]: placement only, no numbers. */
@Composable
internal fun CaLayoutPreview(layout: CaLayout, modifier: Modifier = Modifier) {
    val colors = appColors
    val ink = colors.foreground
    val inks = rememberSccGlide(LocalSccInk.current)
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier.fillMaxWidth().height(PREVIEW_HEIGHT).clip(shape).background(colors.background)
            .border(1.dp, colors.input, shape),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val sketch = Sketch(
                ink = ink,
                carriers = listOf(ink.copy(alpha = 0.6f)) + (1..6).map { inks[it].copy(alpha = 0.9f) },
                page = colors.background,
            )
            when (layout) {
                CaLayout.ONE_BLOCK -> oneBlock(sketch)
                CaLayout.TWO_COLUMNS -> twoColumns(sketch)
                CaLayout.TABLES -> tables(sketch)
                CaLayout.CARDS -> cards(sketch)
            }
            fade(sketch)
        }
    }
}

private val PREVIEW_HEIGHT = 168.dp

/** Sketch colours: page ink and background, and each carrier's ink, primary first. */
private class Sketch(val ink: Color, val carriers: List<Color>, val page: Color) {
    val label = ink.copy(alpha = 0.22f)
    val track = ink.copy(alpha = 0.07f)
    val card = ink.copy(alpha = 0.045f)
    val line = ink.copy(alpha = 0.07f)
}

/** A matrix line's content: text, or a bar for a level (legend colours) or an amount. */
private enum class Kind(val color: Color?, val fills: FloatArray) {
    TEXT(null, FloatArray(7)),
    RSRP(Color(0xFFC3C23A), floatArrayOf(0.62f, 0.48f, 0.55f, 0.4f, 0.58f, 0.36f, 0.5f)),
    SINR(Color(0xFFE07B2A), floatArrayOf(0.46f, 0.3f, 0.52f, 0.38f, 0.26f, 0.42f, 0.34f)),
    BLER(Color(0xFF22B04B), floatArrayOf(0.2f, 0.28f, 0.12f, 0.35f, 0.18f, 0.3f, 0.15f)),
    AMOUNT(AmountBlue, floatArrayOf(0.8f, 0.7f, 0.4f, 0.6f, 0.36f, 0.55f, 0.42f)),
    CQI(CqiAmber, floatArrayOf(0.45f, 0.38f, 0.4f, 0.3f, 0.35f, 0.28f, 0.33f)),
}

private const val TEXT_H = 3.5f

/** A text placeholder: a short rounded line. */
private fun DrawScope.word(x: Float, y: Float, width: Float, color: Color) =
    drawRoundRect(color, Offset(x, y), Size(width, TEXT_H.dp.toPx()), CornerRadius((TEXT_H / 2).dp.toPx()))

/** A carrier's value across [width]: a centred text placeholder, or a bar filled to its level. */
private fun DrawScope.value(x: Float, y: Float, width: Float, height: Float, kind: Kind, slot: Int, sketch: Sketch) {
    val color = kind.color
    if (color == null) {
        val wide = width * 0.6f
        word(x + (width - wide) / 2, y + (height - TEXT_H.dp.toPx()) / 2, wide, sketch.carriers[slot])
        return
    }
    val radius = CornerRadius(2.dp.toPx())
    drawRoundRect(sketch.track, Offset(x, y), Size(width, height), radius)
    drawRoundRect(color.copy(alpha = 0.8f), Offset(x, y), Size(width * kind.fills[slot], height), radius)
}

private fun DrawScope.card(x: Float, y: Float, width: Float, height: Float, sketch: Sketch) =
    drawRoundRect(sketch.card, Offset(x, y), Size(width, height), CornerRadius(6.dp.toPx()))

/**
 * Matrix lines over [groups] (columns of one or two carriers) in [columns], names at the left, flush to the columns.
 * Returns the bottom y.
 */
private fun DrawScope.matrix(
    top: Float, groups: List<List<Int>>, kinds: List<Kind>, sketch: Sketch, columns: Int = groups.size,
): Float {
    val side = 16.dp.toPx()
    val gap = 4.dp.toPx()
    val item = 7.dp.toPx()
    val pairGap = 2.dp.toPx()
    val rowHeight = if (groups.any { it.size > 1 }) item * 2 + pairGap else item
    val rowGap = if (columns > 2) 5.dp.toPx() else 3.5.dp.toPx()
    val names = size.width * (if (columns > 2) 0.2f else 0.27f)
    val column = (size.width - 2 * side - names - gap * columns) / columns
    fun left(index: Int) = side + names + gap + index * (column + gap)
    var y = top
    for (index in groups.indices) word(left(index) + column * 0.25f, y, column * 0.5f, sketch.label)
    y += 9.dp.toPx()
    for (kind in kinds) {
        val name = names * 0.72f
        word(side + names - name, y + (rowHeight - TEXT_H.dp.toPx()) / 2, name, sketch.label)
        groups.forEachIndexed { index, group ->
            if (group.size == 1) {
                value(left(index), y + (rowHeight - item) / 2, column, item, kind, group[0], sketch)
            } else {
                group.forEachIndexed { k, slot -> value(left(index), y + k * (item + pairGap), column, item, kind, slot, sketch) }
            }
        }
        y += rowHeight + rowGap
    }
    return y - rowGap
}

/** The default layout: a column per carrier, five in a line, the other two in a block below that runs off the bottom. */
private fun DrawScope.oneBlock(sketch: Sketch) {
    val outer = 6.dp.toPx()
    val kinds = listOf(Kind.TEXT, Kind.TEXT, Kind.RSRP, Kind.SINR, Kind.BLER, Kind.AMOUNT, Kind.CQI)
    var top = outer
    for (line in listOf(0..4, 5..6)) {
        val bottom = matrix(top + 6.dp.toPx(), line.map { listOf(it) }, kinds, sketch, columns = 5) + 6.dp.toPx()
        card(outer, top, size.width - 2 * outer, bottom - top, sketch)
        top = bottom + 6.dp.toPx()
    }
}

/** Two columns per block, blocks stacked. */
private fun DrawScope.twoColumns(sketch: Sketch) {
    val outer = 6.dp.toPx()
    val kinds = listOf(Kind.TEXT, Kind.RSRP, Kind.AMOUNT)
    var top = outer
    for (block in listOf(listOf(listOf(0), listOf(1, 2)), listOf(listOf(3, 4), listOf(5, 6)))) {
        val height = 9.dp.toPx() + kinds.size * 19.5.dp.toPx() + 8.dp.toPx()
        card(outer, top, size.width - 2 * outer, height, sketch)
        matrix(top + 6.dp.toPx(), block, kinds, sketch)
        top += height + 6.dp.toPx()
    }
}

/** One table per value kind, one carrier per row; the second table runs off the bottom. */
private fun DrawScope.tables(sketch: Sketch) {
    val side = 10.dp.toPx()
    val inner = 8.dp.toPx()
    val row = 12.dp.toPx()
    val gap = 4.dp.toPx()
    val name = 9.dp.toPx()
    val weights = floatArrayOf(0.6f, 0.55f, 1f, 0.7f, 1.1f, 1f)
    val kinds = listOf(Kind.TEXT, Kind.TEXT, Kind.TEXT, Kind.TEXT, Kind.RSRP, Kind.SINR)
    val schedulingKinds = listOf(Kind.TEXT, Kind.TEXT, Kind.TEXT, Kind.TEXT, Kind.AMOUNT, Kind.AMOUNT)
    val width = size.width - 2 * side - 2 * inner - name - gap * weights.size
    val total = weights.sum()
    var y = 6.dp.toPx()
    for (table in listOf(kinds, schedulingKinds)) {
        word(side + 2.dp.toPx(), y, 34.dp.toPx(), sketch.label)
        y += 8.dp.toPx()
        // Column headers.
        var x = side + inner + name + gap
        for (weight in weights) {
            val w = width * weight / total
            word(x + w * 0.2f, y, w * 0.6f, sketch.label)
            x += w + gap
        }
        y += 7.dp.toPx()
        card(side, y, size.width - 2 * side, row * 7 + 4.dp.toPx(), sketch)
        y += 2.dp.toPx()
        for (slot in 0..6) {
            if (slot > 0) drawRect(sketch.line, Offset(side + inner, y), Size(size.width - 2 * side - 2 * inner, 1f))
            word(side + inner, y + (row - TEXT_H.dp.toPx()) / 2, name * 0.8f, sketch.carriers[slot])
            x = side + inner + name + gap
            table.forEachIndexed { index, kind ->
                val w = width * weights[index] / total
                value(x, y + 2.5.dp.toPx(), w, row - 5.dp.toPx(), kind, slot, sketch)
                x += w + gap
            }
            y += row
        }
        y += 8.dp.toPx()
    }
}

/** One card per carrier: name and rate, a row of level bars, a row of scheduling bars, a text row. */
private fun DrawScope.cards(sketch: Sketch) {
    val side = 10.dp.toPx()
    val inner = 8.dp.toPx()
    val gap = 4.dp.toPx()
    val bar = 7.dp.toPx()
    val height = 48.dp.toPx()
    var y = 6.dp.toPx()
    for (slot in 0..3) {
        card(side, y, size.width - 2 * side, height, sketch)
        val left = side + inner
        val right = size.width - side - inner
        word(left, y + 7.dp.toPx(), 20.dp.toPx(), sketch.carriers[slot])
        word(left + 30.dp.toPx(), y + 7.dp.toPx(), (right - left) * 0.42f, sketch.carriers[slot])
        word(right - 34.dp.toPx(), y + 7.dp.toPx(), 34.dp.toPx(), sketch.carriers[slot])
        val third = (right - left - 2 * gap) / 3
        listOf(Kind.RSRP, Kind.SINR, Kind.BLER).forEachIndexed { index, kind ->
            value(left + index * (third + gap), y + 16.dp.toPx(), third, bar, kind, slot, sketch)
        }
        listOf(Kind.AMOUNT, Kind.AMOUNT, Kind.CQI).forEachIndexed { index, kind ->
            value(left + index * (third + gap), y + 27.dp.toPx(), third, bar, kind, slot, sketch)
        }
        word(left, y + 38.5.dp.toPx(), (right - left) * 0.5f, sketch.label)
        y += height + 6.dp.toPx()
    }
}

/** Fades the sketch's bottom into the background, for layouts that continue below. */
private fun DrawScope.fade(sketch: Sketch) {
    val height = 30.dp.toPx()
    drawRect(
        Brush.verticalGradient(listOf(Color.Transparent, sketch.page), startY = size.height - height, endY = size.height),
        Offset(0f, size.height - height), Size(size.width, height),
    )
}
