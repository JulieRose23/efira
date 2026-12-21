package com.efira.app.ui.components

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.offset

/** What the system covers at the window's left and right on a phone on its side: the navigation buttons, the camera. */
val sideInsets: WindowInsets
    @Composable get() = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)

/**
 * Keeps the content clear of [sideInsets], read at layout. Consumes nothing, so a child widened back over them
 * ([acrossSides]) still finds them for its own content; inside, padding by the navigation bars is for the bottom only.
 */
@Composable
fun Modifier.clearOfSides(): Modifier {
    val sides = sideInsets
    return layout { measurable, constraints ->
        val left = sides.getLeft(this, layoutDirection)
        val both = left + sides.getRight(this, layoutDirection)
        val placeable = measurable.measure(constraints.offset(horizontal = -both))
        layout(constraints.constrainWidth(placeable.width + both), placeable.height) { placeable.place(left, 0) }
    }
}

/** Widens a child as wide as its [clearOfSides] parent to the whole window, for what is drawn from edge to edge. */
@Composable
fun Modifier.acrossSides(): Modifier {
    val sides = sideInsets
    return layout { measurable, constraints ->
        val left = sides.getLeft(this, layoutDirection)
        val both = left + sides.getRight(this, layoutDirection)
        val placeable = measurable.measure(constraints.offset(horizontal = both))
        layout(constraints.constrainWidth(placeable.width - both), placeable.height) { placeable.place(-left, 0) }
    }
}
