package com.efira.app.ui.settings

import android.view.View
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.traverseAncestors
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.theme.appColors
import kotlin.math.max
import kotlin.math.min

/**
 * Screen positions of identities, for their screenshot covers ([ScreenshotCover]). [hideId] wraps an
 * identity in two marks inside whatever text contains it ("1300 / ⟨494⟩"); this file's [Text] (used instead of
 * Material's) strips the marks, renders the text as usual and records where the identities are.
 *
 * An identity rendered by any other Text would go uncovered, so files that call [hideId] import this one.
 */
internal object CoveredIds {
    /** The marks are Unicode isolates, so they stay invisible if another Text renders them. */
    const val START = '⁦'
    const val END = '⁩'

    /** Texts with identities currently on screen. */
    val spots = LinkedHashSet<IdSpotsNode>()

    /** Glass panels by what they blur: an identity under one isn't visible and needs no cover (MainScreen). */
    var glass: List<GlassState> = emptyList()

    /** The window with covers; text in another window (a dialog) shows dashes. */
    var window by mutableStateOf<View?>(null)

    /**
     * True once the window is excluded from Android's captures, so identities may be drawn. Until then they stay
     * blank: a frame drawn earlier could end up in a screen recording.
     */
    var covered by mutableStateOf(false)

    /** Called when a text with identities appears or goes. */
    var onChange: (() -> Unit)? = null

    fun mark(text: String): String = START + text + END
}

/** A text without its marks, with the identities' ranges. */
internal class MarkedText(val text: AnnotatedString, val ids: List<TextRange>) {
    /** The text with each identity replaced by a dash. */
    fun dashed(): AnnotatedString = buildAnnotatedString {
        var from = 0
        for (id in ids) {
            append(text.subSequence(from, id.start))
            append(HiddenIds.DASH)
            from = id.end
        }
        append(text.subSequence(from, text.length))
    }
}

/** [text] without its marks; null if it has none. */
internal fun unmark(text: AnnotatedString): MarkedText? {
    if (text.text.indexOf(CoveredIds.START) < 0) return null
    val ids = ArrayList<TextRange>()
    val plain = buildAnnotatedString {
        var from = 0
        var opened = -1
        for (i in text.text.indices) {
            val mark = text.text[i]
            if (mark != CoveredIds.START && mark != CoveredIds.END) continue
            if (i > from) append(text.subSequence(from, i))
            from = i + 1
            if (mark == CoveredIds.START) {
                if (opened < 0) opened = length
            } else if (opened >= 0) {
                if (length > opened) ids += TextRange(opened, length)
                opened = -1
            }
        }
        if (from < text.length) append(text.subSequence(from, text.length))
        // Truncated before the end mark: the identity runs to the text's end.
        if (opened in 0 until length) ids += TextRange(opened, length)
    }
    return MarkedText(plain, ids)
}

/** Material's Text, with identities ([hideId]) covered in screenshots. */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    autoSize: TextAutoSize? = null,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    style: TextStyle = LocalTextStyle.current,
) {
    if (text.indexOf(CoveredIds.START) < 0) {
        androidx.compose.material3.Text(
            text, modifier, color, autoSize, fontSize, fontStyle, fontWeight, fontFamily, letterSpacing, textDecoration, textAlign,
            lineHeight, overflow, softWrap, maxLines, minLines, onTextLayout, style,
        )
    } else {
        Text(
            remember(text) { AnnotatedString(text) }, modifier, color, autoSize, fontSize, fontStyle, fontWeight, fontFamily, letterSpacing, textDecoration,
            textAlign, lineHeight, overflow, softWrap, maxLines, minLines, emptyMap(), onTextLayout ?: {}, style,
        )
    }
}

/** As above, for an [AnnotatedString]. */
@Composable
fun Text(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    autoSize: TextAutoSize? = null,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    inlineContent: Map<String, InlineTextContent> = mapOf(),
    onTextLayout: (TextLayoutResult) -> Unit = {},
    style: TextStyle = LocalTextStyle.current,
) {
    val marked = remember(text) { unmark(text) }
    // Long screenshots are the app's own rendering of its pages and bypass the covers (Android's, or the app's own
    // full-page capture in ui/shot); a dialog is a window without covers. Both get dashes.
    val dashes = marked != null && (LocalScrollCaptureInProgress.current || com.efira.app.ui.shot.LocalLongShot.current || LocalView.current.rootView !== CoveredIds.window)
    var shown = text
    var over = modifier
    var laidOut = onTextLayout
    if (marked != null) {
        shown = if (dashes) remember(marked) { marked.dashed() } else marked.text
        if (!dashes) {
            val place = remember { TextPlace() }
            over = modifier then IdSpotsElement(place, marked, coverColor(), appColors.background)
            laidOut = { layout ->
                place.layout = layout
                onTextLayout(layout)
            }
        }
    }
    androidx.compose.material3.Text(
        shown, over, color, autoSize, fontSize, fontStyle, fontWeight, fontFamily, letterSpacing, textDecoration, textAlign,
        lineHeight, overflow, softWrap, maxLines, minLines, inlineContent, laidOut, style,
    )
}

/** Cover colour: a muted theme grey, opaque so it looks the same over any background. */
@Composable
private fun coverColor(): Color {
    val colors = appColors
    return remember(colors) { colors.mutedForeground.copy(alpha = if (colors.isDark) 0.34f else 0.30f).compositeOver(colors.background) }
}

/** The text's last layout. */
internal class TextPlace {
    var layout: TextLayoutResult? = null
}

/**
 * Says that the content fades with [opacity], so the bars over its identities fade too. Goes with the graphicsLayer that
 * does the fading.
 */
internal fun Modifier.coversFade(opacity: () -> Float): Modifier = this then CoversNoteElement(CoversNote.FADE, opacity)

/** Says that the content is blurred with [radius] (px), so the bars over its identities are too. */
internal fun Modifier.coversBlur(radius: () -> Float): Modifier = this then CoversNoteElement(CoversNote.BLUR, radius)

/** Says that black of this [opacity] lies over the content, so the bars over its identities darken too. */
internal fun Modifier.coversShade(opacity: () -> Float): Modifier = this then CoversNoteElement(CoversNote.SHADE, opacity)

/**
 * Says when the glass panel inside is opaque: identities under it then need no bars. Without it that is only assumed
 * once the window has been still for a while ([ScreenshotCover]), which live pages may never be.
 */
internal fun Modifier.coversWhole(whole: () -> Boolean): Modifier = this then CoversNoteElement(CoversNote.WHOLE) { if (whole()) 1f else 0f }

/** [coversWhole] for a panel that comes and goes with this AnimatedVisibility: opaque between its entrance and exit. */
internal fun AnimatedVisibilityScope.coversWhole(): Modifier =
    Modifier.coversWhole { transition.currentState == EnterExitState.Visible && transition.targetState == EnterExitState.Visible }

private enum class CoversNote { FADE, BLUR, SHADE, WHOLE }

private data class CoversNoteElement(val note: CoversNote, val value: () -> Float) : ModifierNodeElement<CoversNoteNode>() {
    override fun create() = CoversNoteNode(note, value)

    override fun update(node: CoversNoteNode) {
        node.note = note
        node.value = value
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "covers"
        properties["note"] = note
    }
}

private class CoversNoteNode(var note: CoversNote, var value: () -> Float) : Modifier.Node(), TraversableNode {
    override val traverseKey: Any get() = CoversNoteKey
}

private object CoversNoteKey

/**
 * What the ancestors say of an identity or a panel: its [opacity], whether it is in content that blurs ([blurs]) and by
 * how much now ([blur], px), the black over it ([shade]), and whether a panel is surely opaque ([whole]).
 */
internal class Standing(val opacity: Float, val blurs: Boolean, val blur: Float, val shade: Float, val whole: Boolean)

internal fun DelegatableNode.standing(): Standing {
    var opacity = 1f
    var blurs = false
    var blur = 0f
    var shade = 0f
    var told = false
    var whole = true
    traverseAncestors(CoversNoteKey) {
        it as CoversNoteNode
        val value = it.value()
        when (it.note) {
            CoversNote.FADE -> opacity *= value
            CoversNote.BLUR -> {
                blurs = true
                blur = max(blur, value)
            }
            CoversNote.SHADE -> shade = max(shade, value)
            CoversNote.WHOLE -> {
                told = true
                if (value < 1f) whole = false
            }
        }
        true
    }
    return Standing(opacity.coerceIn(0f, 1f), blurs, blur, shade.coerceIn(0f, 1f), told && whole && opacity >= 1f)
}

private data class IdSpotsElement(val place: TextPlace, val marked: MarkedText, val color: Color, val background: Color) : ModifierNodeElement<IdSpotsNode>() {
    override fun create() = IdSpotsNode(place, marked, color, background)

    override fun update(node: IdSpotsNode) {
        node.place = place
        node.marked = marked
        node.color = color
        node.background = background
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "idSpots"
    }
}

/** Tracks where a text's identities are on screen; they are drawn only once [CoveredIds.covered]. */
internal class IdSpotsNode(var place: TextPlace, var marked: MarkedText, var color: Color, var background: Color) :
    Modifier.Node(), GlobalPositionAwareModifierNode, DrawModifierNode {
    var coordinates: LayoutCoordinates? = null
        private set

    override fun onAttach() {
        CoveredIds.spots += this
        CoveredIds.onChange?.invoke()
    }

    override fun onDetach() {
        CoveredIds.spots -= this
        coordinates = null
        CoveredIds.onChange?.invoke()
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
    }

    override fun ContentDrawScope.draw() {
        if (CoveredIds.covered) {
            drawContent()
            return
        }
        // Not laid out for the current text yet: draw nothing.
        val layout = place.layout?.takeIf { it.layoutInput.text.text == marked.text.text } ?: return
        val side = COVER_SIDE.toPx()
        val blank = Path()
        for (id in marked.ids) {
            layout.linesOf(id) { line ->
                layout.placeIn(line, id)?.let { blank.addRect(Rect(it.left - side, it.top, it.right + side, it.bottom)) }
            }
        }
        clipPath(blank, ClipOp.Difference) { this@draw.drawContent() }
    }

    /** Each identity's visible rectangles in window coordinates, one per line. */
    inline fun forEach(each: (Rect) -> Unit) {
        val at = coordinates?.takeIf { it.isAttached } ?: return
        val clip = at.boundsInWindow()
        if (clip.isEmpty) return
        val layout = place.layout
        if (layout == null || layout.layoutInput.text.text != marked.text.text) {
            // Not laid out for the current text yet: cover its whole bounds.
            each(clip)
            return
        }
        for (id in marked.ids) {
            layout.linesOf(id) { line ->
                val place = layout.placeIn(line, id) ?: return@linesOf
                val a = at.localToWindow(place.topLeft)
                val b = at.localToWindow(place.bottomRight)
                // Clipped to the text's visible area (the cover adds a hair at the sides).
                val rect = Rect(max(min(a.x, b.x), clip.left), max(min(a.y, b.y), clip.top), min(max(a.x, b.x), clip.right), min(max(a.y, b.y), clip.bottom))
                if (rect.width > 0f && rect.height > 0f) each(rect)
            }
        }
    }
}

/** How far a cover extends past an identity's sides. */
internal val COVER_SIDE = 1.5.dp

/** Calls [each] for every line [id] spans. */
internal inline fun TextLayoutResult.linesOf(id: TextRange, each: (Int) -> Unit) {
    val last = getLineForOffset(id.end).coerceAtMost(lineCount - 1)
    for (line in getLineForOffset(id.start)..last) each(line)
}

/** The part of [line] that [id] occupies, in text-local pixels; null if none. */
internal fun TextLayoutResult.placeIn(line: Int, id: TextRange): Rect? {
    val from = max(id.start, getLineStart(line))
    // Beyond the line's end (or an ellipsis cut): extend to the line's edge.
    val end = getLineEnd(line, visibleEnd = true)
    if (from >= max(end, from + 1) || id.end <= from) return null
    val left = if (from <= getLineStart(line)) getLineLeft(line) else getHorizontalPosition(from, true)
    val right = if (id.end >= end) getLineRight(line) else getHorizontalPosition(id.end, true)
    val rect = Rect(Offset(min(left, right), getLineTop(line)), Offset(max(left, right), getLineBottom(line)))
    return if (rect.width > 0f && rect.height > 0f) rect else null
}
