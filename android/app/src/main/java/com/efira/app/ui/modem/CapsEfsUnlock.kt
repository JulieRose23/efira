package com.efira.app.ui.modem

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.qc.PartitionBackups
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.DescriptionStyle
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetDialog
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map

/** The editor lock in the title bar: closed is read-only, open allows writes. */
@Composable
internal fun EfsLockButton(lock: EfsLock) {
    val colors = appColors
    val tint by animateColorAsState(if (lock.open) colors.amber else colors.foreground, tween(SWAP_IN_MS), label = "efs-lock-colour")
    Box(
        Modifier.height(40.dp).pressable({ lock.toggle() }, shape = RoundedCornerShape(20.dp), pressedScale = 0.96f).padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(lock.open, transitionSpec = { swap() }, contentAlignment = Alignment.CenterEnd, label = "efs-lock") { open ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(if (open) R.drawable.ic_unlock else R.drawable.ic_lock, tint = tint, size = 18.dp)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(if (open) R.string.efs_lock else R.string.efs_unlock), style = AppType.xsMedium, color = tint, maxLines = 1)
            }
        }
    }
}

/** A control there only while [shown] (the editor unlocked), fading in its place; the row around animates its size. */
@Composable
internal fun WhileUnlocked(shown: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(shown, enter = fadeIn(tween(SWAP_IN_MS)), exit = fadeOut(tween(SWAP_OUT_MS)), label = "efs-unlocked") { content() }
}

@Composable
internal fun LockedNote(editor: EfsEditor, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        !editor.unlocked, label = "efs-locked-note",
        enter = fadeIn(tween(SWAP_IN_MS)) + expandVertically(tween(EFS_SIZE_MS)), exit = fadeOut(tween(SWAP_OUT_MS)) + shrinkVertically(tween(EFS_SIZE_MS)),
    ) { EfsNote(stringResource(R.string.efs_locked_note), modifier) }
}

/**
 * The warning before the editor unlocks, with a backup of the modem's partitions to make first. Unlocking without one
 * stays possible, but not while one is being made: a write then would leave the copy half old, half new.
 */
@Composable
internal fun EfsUnlockDialog(
    backups: PartitionBackups,
    onUnlock: () -> Unit,
    kind: com.efira.app.modem.qc.BackupKind = com.efira.app.modem.qc.BackupKind.QUALCOMM,
    @StringRes title: Int = R.string.efs_unlock_title,
    @StringRes note: Int = R.string.efs_unlock_note,
    risks: List<Int> = listOf(R.string.efs_unlock_risk_signal, R.string.efs_unlock_risk_reset, R.string.efs_unlock_risk_undo),
    @StringRes backupNote: Int = R.string.efs_backup_first_note,
    onDismiss: () -> Unit,
) {
    val state by backups.state.collectAsStateWithLifecycle()
    val saved = state.newest != null
    val panel = remember { BringIntoViewRequester() }
    // In a low window the panel is below the fold: scrolled to as a backup starts and ends, once its new size is laid out.
    LaunchedEffect(backups) {
        backups.state.map { it.making }.distinctUntilChanged().dropWhile { !it }.collectLatest {
            delay(EFS_SIZE_MS.toLong())
            panel.bringIntoView()
        }
    }
    SetDialog(
        stringResource(title),
        description = stringResource(note),
        onDismiss = onDismiss,
        footer = {
            FadingButton(stringResource(if (saved) R.string.efs_unlock else R.string.backup_take), BtnKind.PRIMARY, !state.making) {
                if (saved) onUnlock() else backups.make(kind)
            }
            FadingButton(stringResource(if (saved) R.string.efs_backup_again else R.string.efs_unlock_anyway), BtnKind.OUTLINE, !state.making) {
                if (saved) backups.make(kind) else onUnlock()
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (risk in risks) Risk(risk)
        }
        BackupPanel(state, backups, backupNote, Modifier.bringIntoViewRequester(panel))
    }
}

@Composable
private fun Risk(@StringRes text: Int) {
    val colors = appColors
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("•", style = DescriptionStyle, color = colors.mutedForeground)
        Text(stringResource(text), style = DescriptionStyle, color = colors.foreground, modifier = Modifier.weight(1f))
    }
}

private enum class BackupStep { NONE, MAKING, MADE }

private val PartitionBackups.State.step: BackupStep get() = if (making) BackupStep.MAKING else if (newest != null) BackupStep.MADE else BackupStep.NONE

@Composable
private fun BackupPanel(state: PartitionBackups.State, backups: PartitionBackups, @StringRes firstNote: Int, modifier: Modifier) {
    val colors = appColors
    val context = LocalContext.current
    val tint by animateColorAsState(if (state.step == BackupStep.MADE) colors.emerald else colors.amber, tween(EFS_SIZE_MS), label = "efs-backup-colour")
    // The state itself is the target, so what fades out keeps what it showed.
    AnimatedContent(
        state, modifier.fillMaxWidth().background(tint.copy(alpha = if (colors.isDark) 0.14f else 0.1f), RoundedCornerShape(10.dp)),
        transitionSpec = { swap(clip = true) }, contentKey = { it.step }, label = "efs-backup",
    ) { shown ->
        val step = shown.step
        val newest = shown.newest
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.padding(top = 1.dp).size(18.dp), contentAlignment = Alignment.Center) {
                if (step == BackupStep.MAKING) Spinner(colors.amber, 16.dp)
                else AppIcon(if (step == BackupStep.MADE) R.drawable.ic_check_circle else R.drawable.ic_alert_circle, tint = if (step == BackupStep.MADE) colors.emerald else colors.amber, size = 18.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val title = when (step) {
                    BackupStep.NONE -> R.string.efs_backup_first
                    BackupStep.MAKING -> R.string.efs_backup_making
                    BackupStep.MADE -> R.string.efs_backup_made
                }
                Text(stringResource(title), style = AppType.smMedium, color = colors.foreground)
                when {
                    step == BackupStep.MAKING -> Text(stringResource(R.string.backup_reading, shown.part.orEmpty()), style = DescriptionStyle, color = colors.foreground)
                    newest != null -> {
                        Text(backupLine(newest), style = DescriptionStyle, color = colors.foreground)
                        // The app's own folder goes with the app.
                        Text(stringResource(if (newest.file != null) R.string.efs_backup_keep_app else R.string.efs_backup_keep), style = DescriptionStyle, color = colors.foreground)
                    }
                    else -> Text(stringResource(firstNote), style = DescriptionStyle, color = colors.foreground)
                }
                if (step != BackupStep.MAKING) shown.error?.let {
                    Text(stringResource(if (newest != null) R.string.efs_backup_failed_new else R.string.efs_backup_failed, it), style = DescriptionStyle, color = colors.destructive)
                }
            }
            if (step == BackupStep.MADE && newest != null) SetButton(stringResource(R.string.backup_share), { shareBackup(context, backups, newest) }, size = BtnSize.SM)
        }
    }
}

/** Crossfades only the label: two whole buttons would dim the fill halfway. */
@Composable
private fun FadingButton(label: String, kind: BtnKind, enabled: Boolean, onClick: () -> Unit) {
    SetButton(null, onClick, Modifier.fillMaxWidth(), kind, enabled = enabled, mark = { tint ->
        AnimatedContent(label, transitionSpec = { swap() }, contentAlignment = Alignment.Center, label = "efs-unlock-button") { text ->
            Text(text, style = AppType.smMedium, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    })
}

/** The old content fades out, then the new one in, while the size follows. */
private fun swap(clip: Boolean = false) = ContentTransform(
    fadeIn(tween(SWAP_IN_MS, delayMillis = SWAP_OUT_MS / 2)), fadeOut(tween(SWAP_OUT_MS)),
    sizeTransform = SizeTransform(clip) { _, _ -> tween(EFS_SIZE_MS) },
)

private const val SWAP_IN_MS = 200
private const val SWAP_OUT_MS = 120
internal const val EFS_SIZE_MS = 240
