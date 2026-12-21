package com.efira.app.ui.modem

import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * A menu's size following its content: the width is the content's widest row (its max intrinsic width), the height the
 * content's. animateContentSize lays the content out at the new width at once and lines it up with the start of a box
 * that is still growing, so in a menu hung from its end edge the end-side controls jump out and back; here the content
 * is laid out at each frame's width. Per-frame springs ([FrameSpring]) follow a height that a row's own expand changes
 * on every frame, where a restarted tween would lag behind it. Content taller than the shown height is clipped.
 */
internal fun Modifier.menuSize(): Modifier = this then MenuSizeElement

private data object MenuSizeElement : ModifierNodeElement<MenuSizeNode>() {
    override fun create() = MenuSizeNode()

    override fun update(node: MenuSizeNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "menuSize"
    }
}

private class MenuSizeNode : Modifier.Node(), LayoutModifierNode {
    private val width = FrameSpring(MENU_STIFFNESS, 1f)
    private val height = FrameSpring(MENU_STIFFNESS, 1f)

    // Targets as state for the springs' snapshotFlow; measure only writes them.
    private val wantWidth = mutableFloatStateOf(0f)
    private val wantHeight = mutableFloatStateOf(0f)

    // Plain fields: the springs call invalidateMeasurement() instead of measure reading state.
    private var shownWidth = 0f
    private var shownHeight = 0f
    private var sized = false

    override fun onAttach() {
        coroutineScope.launch { follow(width, { wantWidth.floatValue }) { shownWidth = it; invalidateMeasurement() } }
        coroutineScope.launch { follow(height, { wantHeight.floatValue }) { shownHeight = it; invalidateMeasurement() } }
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val target = measurable.maxIntrinsicWidth(constraints.maxHeight).coerceIn(constraints.minWidth, constraints.maxWidth)
        // The first size is taken as it is: the menu's own entrance moves it.
        if (!sized) {
            width.value = target.toFloat()
            shownWidth = target.toFloat()
        }
        wantWidth.floatValue = target.toFloat()
        val w = shownWidth.roundToInt().coerceIn(constraints.minWidth, constraints.maxWidth)
        val placeable = measurable.measure(constraints.copy(minWidth = w, maxWidth = w))
        if (!sized) {
            height.value = placeable.height.toFloat()
            shownHeight = placeable.height.toFloat()
            sized = true
        }
        wantHeight.floatValue = placeable.height.toFloat()
        val h = shownHeight.roundToInt().coerceIn(constraints.minHeight, constraints.maxHeight)
        return layout(w, h) { placeable.place(0, 0) }
    }
}

/** Critically damped: about 170 ms to within half a pixel of a 9 dp change, as the bars' room (ModemScreen). */
private const val MENU_STIFFNESS = 1200f
