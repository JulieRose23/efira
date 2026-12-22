package com.efira.app.ui.modem

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.Highlight
import com.efira.app.core.Highlights
import com.efira.app.modem.CellLock
import com.efira.app.modem.GsmCellId
import com.efira.app.modem.Rat
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.coversWhole
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * A long-pressed cell: SIM slot, the cell of [rat], its row's screen bounds, and the PCIs heard on its channel, now or
 * [then] (when the page was held). [locks]: the cell can be locked here; [band] and [channel]: its highlight keys;
 * [gsm]: a GSM cell's whole identity, where known.
 */
internal class LockMenu(
    val slot: Int, val cell: CellLock, val bounds: Rect, val heard: List<Int>, val rat: Rat = Rat.LTE, val then: Boolean = false,
    val locks: Boolean = true, val band: String? = null, val channel: String? = null, val gsm: GsmCellId? = null,
) {
    val nr: Boolean get() = rat == Rat.NR
    val older: Boolean get() = rat == Rat.GSM || rat == Rat.WCDMA
}

/**
 * Locks to a cell alone (channel + PCI) or to its whole channel, or releases a lock. [wholeChannel]: the modem
 * locks a channel as such (Shannon; Qualcomm, SIM 2 via a restart); otherwise a channel lock covers every listed cell
 * on it (heard now, or when the page was held). [barRoom]: the height of bars above the floating bar (replay, speed
 * test), kept clear. [standalone]: an NR cell lock is SA (Shannon, MediaTek). [restarts]: an LTE channel lock is set
 * and cleared by a modem restart (Qualcomm SIM 2); so is a GSM or 3G lock whichever it is. [blocked]: whether the GSM
 * cell, or the LTE cell's channel, is told to be avoided, null where it can't be.
 */
@Composable
internal fun LockMenuOverlay(
    menu: LockMenu,
    origin: Offset,
    barRoom: Dp,
    locked: List<CellLock>,
    wholeChannel: Boolean,
    standalone: Boolean,
    restarts: Boolean,
    onChannel: () -> Unit,
    /** Null when a lock can't include a PCI (Android's radio HAL, without root): only the channel is offered. */
    onCell: (() -> Unit)?,
    onRelease: () -> Unit,
    blocked: Boolean? = null,
    onBlock: () -> Unit = {},
    /** The highlights in use, to show which of the cell's band and channel are marked. */
    highlights: Highlights,
    /** Adds the highlight of a band or channel key, or removes it if set. */
    onHighlight: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = appColors
    val cell = menu.cell
    BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss))
    val shown = remember { MutableTransitionState(false).apply { targetState = true } }
    Layout(
        content = {
            AnimatedVisibility(
                shown,
                enter = fadeIn(tween(100)) + scaleIn(tween(100), initialScale = 0.95f, transformOrigin = TransformOrigin(1f, 0f)),
            ) {
                GlassBox(colors.glassSheet, RoundedCornerShape(10.dp), coversWhole().widthIn(min = 240.dp, max = 320.dp), shadow = 8.dp) {
                    Column(Modifier.padding(4.dp).width(IntrinsicSize.Max)) {
                        val channel = if (menu.nr) (if (standalone) "NR SA · ARFCN" else "NR-ARFCN") else channelLabel(menu.rat)
                        val code = if (cell.pci < 0) null else if (menu.rat == Rat.GSM) CellLock.bsicText(cell.pci) else cell.pci.toString()
                        val head = if (menu.locks) listOfNotNull("$channel ${cell.earfcn}", code?.let { "${idLabel(menu.rat)} $it" }).joinToString(" · ") else listOfNotNull(menu.band, menu.channel?.let(::highlightName)).joinToString(" · ")
                        Text(head, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 4.dp))
                        if (menu.locks) {
                            val channelHeld = locked.isNotEmpty() && locked.all { it.earfcn == cell.earfcn } && (CellLock(cell.earfcn, -1) in locked || locked.size > 1)
                            val restart = stringResource(R.string.modem_lock_restarts)
                            val heldWhole = locked.any { it.pci < 0 }
                            fun said(detail: String, restarting: Boolean) = if (restarts && !menu.nr && (restarting || menu.older)) "$detail · $restart" else detail
                            if (onCell != null && code != null) Item(
                                stringResource(R.string.modem_lock_cell, cell.earfcn, code),
                                said(stringResource(R.string.modem_lock_cell_only, idLabel(menu.rat), code), heldWhole),
                                checked = locked == listOf(cell), onClick = onCell,
                            )
                            Item(
                                if (menu.older) stringResource(R.string.modem_lock_channel_older, channel, cell.earfcn)
                                else stringResource(if (menu.nr) R.string.modem_lock_channel_nr else R.string.modem_lock_channel, cell.earfcn),
                                if (wholeChannel) said(stringResource(R.string.modem_lock_channel_any), CellLock(cell.earfcn, -1) !in locked)
                                else stringResource(if (menu.then) R.string.modem_lock_channel_heard_then else R.string.modem_lock_channel_heard, menu.heard.joinToString(", ")),
                                checked = channelHeld, onClick = onChannel,
                            )
                            if (locked.isNotEmpty()) {
                                Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(colors.border))
                                Item(stringResource(R.string.modem_lock_release), said(locked.joinToString(", ") { it.text(menu.rat) }, heldWhole), checked = false, icon = R.drawable.ic_unlock, onClick = onRelease)
                            }
                            if (blocked != null) {
                                Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(colors.border))
                                // A GSM cell, or an LTE one's channel.
                                val gsm = menu.rat == Rat.GSM
                                Item(
                                    if (gsm) stringResource(if (blocked) R.string.modem_block_end else R.string.modem_block)
                                    else stringResource(if (blocked) R.string.modem_block_channel_end else R.string.modem_block_channel, cell.earfcn),
                                    if (gsm) stringResource(if (blocked) R.string.modem_block_end_detail else R.string.modem_block_detail)
                                    else stringResource(if (blocked) R.string.modem_block_end_detail else R.string.modem_block_channel_detail) + " · " + stringResource(R.string.modem_lock_restarts),
                                    checked = blocked, icon = R.drawable.ic_block, onClick = onBlock,
                                )
                            }
                        }
                        // The cell's band and channel in their own colours (Customize → Highlights).
                        val keys = listOfNotNull(menu.band, menu.channel)
                        if (menu.locks && keys.isNotEmpty()) Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(colors.border))
                        for (key in keys) {
                            val set = highlights.all.firstOrNull { it.key == key }
                            Item(
                                stringResource(R.string.highlight_menu, highlightName(key)), null,
                                checked = set != null, icon = R.drawable.ic_palette, tint = set?.let { highlightInk(it, colors.isDark) },
                                onClick = { onHighlight(key) },
                            )
                        }
                    }
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { measurables, constraints ->
        val placeable = measurables.first().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val gap = 4.dp.roundToPx()
        val margin = 12.dp.roundToPx()
        // Below the row when it fits above the floating bar and the bars over it, otherwise above the row.
        val under = (menu.bounds.bottom - origin.y).toInt() + gap
        val fits = under + placeable.height <= constraints.maxHeight - (110.dp + barRoom).roundToPx()
        val y = if (fits) under else ((menu.bounds.top - origin.y).toInt() - gap - placeable.height).coerceAtLeast(margin)
        // Ends where the row does: in columns (WideColumns) the table takes only a part of the window.
        val end = (menu.bounds.right - origin.x).toInt().coerceAtMost(constraints.maxWidth - margin)
        val x = (end - placeable.width).coerceAtLeast(margin)
        layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(x, y) }
    }
}

@Composable
private fun Item(title: String, detail: String?, checked: Boolean, icon: Int = R.drawable.ic_lock, tint: androidx.compose.ui.graphics.Color? = null, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(onClick, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppIcon(icon, tint = tint ?: colors.foreground, size = 16.dp)
        Column(Modifier.weight(1f)) {
            Text(title, style = AppType.smMedium, color = colors.foreground, maxLines = 1)
            if (detail != null) Text(detail, style = AppType.xs, color = colors.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (checked) AppIcon(R.drawable.ic_check, tint = colors.primary, size = 16.dp)
        else Box(Modifier.size(16.dp))
    }
}

/** A band ("B20") as it is, a channel key as "EARFCN 1300" or "NR-ARFCN 636666". */
private fun highlightName(key: String): String {
    val item = Highlight(key, 0)
    return if (!item.carrier) key else "${if (item.nr) "NR-ARFCN" else "EARFCN"} ${item.number}"
}
