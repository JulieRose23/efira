package com.efira.app.ui.modem

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.qc.EfsChange
import com.efira.app.modem.qc.EfsFileCopy
import com.efira.app.modem.qc.EfsSnapshotInfo
import com.efira.app.modem.qc.PartitionBackup
import com.efira.app.modem.qc.PartitionBackups
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Whole-EFS snapshots stored on the phone, for diffing against a later state (after writes by the app or other
 * software, an MBN, a firmware update). Comparing takes a fresh snapshot; settings come first, and the modem's own
 * churn (GNSS, search memory, policy state) is collapsed.
 */
@Composable
internal fun ColumnScope.EfsSnapshotsView(modem: ModemMonitor) {
    val colors = appColors
    val scope = rememberCoroutineScope()
    var snapshots by remember { mutableStateOf(modem.efsSnapshotList()) }
    var reading by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var changes by remember { mutableStateOf<List<EfsChange>?>(null) }
    var comparedWith by remember { mutableStateOf<EfsSnapshotInfo?>(null) }
    var opened by remember { mutableStateOf<EfsChange?>(null) }
    var routineShown by remember { mutableStateOf(false) }
    // Settings selected for restore from the snapshot, the second confirmation, then the result.
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    var sure by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    var restored by remember { mutableStateOf<String?>(null) }
    val restart by modem.restart.collectAsStateWithLifecycle()
    val busy = reading != null || restoring
    // A snapshot pending deletion: the first tap arms, the second deletes.
    var deleting by remember { mutableStateOf<String?>(null) }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        reading = 0
        error = null
        scope.launch {
            runCatching { block() }.onFailure { error = it.message ?: it.javaClass.simpleName }
            reading = null
            snapshots = modem.efsSnapshotList()
        }
    }

    val open = opened
    if (open != null) {
        Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).pressable({ opened = null }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_arrow_left, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.modem_forcing_back))
            }
            Text(open.path, style = AppType.monoSm, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
        LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
            item { Contents(stringResource(R.string.efs_snapshot_before), open.before) }
            item { Contents(stringResource(R.string.efs_snapshot_after), open.after) }
            item { Spacer(Modifier.height(16.dp)) }
        }
        return
    }

    Text(stringResource(R.string.efs_snapshot_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp))
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            reading?.let { stringResource(R.string.efs_snapshot_reading, it) }.orEmpty(),
            style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f),
        )
        AppButton(stringResource(R.string.efs_snapshot_take), { run { modem.efsSnapshot { reading = it } } }, height = 34.dp, enabled = !busy, loading = busy)
    }
    error?.let { Problem(it) }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))

    val found = changes
    LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        if (found != null) {
            val settings = found.filter { !it.routine }
            val routine = found.filter { it.routine }
            item {
                Text(
                    stringResource(R.string.efs_snapshot_compared, comparedWith?.let { stamp(it.at) }.orEmpty(), settings.size, routine.size),
                    style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp),
                )
            }
            if (settings.isEmpty()) item { Text(stringResource(R.string.efs_snapshot_same), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            items(settings, key = { "s" + it.path }) { change ->
                ChangeRow(change, checked = change.path in chosen, onCheck = if (change.restorable && !busy) { { chosen = if (change.path in chosen) chosen - change.path else chosen + change.path; sure = false } } else null) { opened = change }
            }
            if (settings.any { it.restorable }) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(if (sure) R.string.efs_restore_warning else R.string.efs_restore_note), style = AppType.xs, color = if (sure) colors.amber else colors.mutedForeground)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            AppButton(
                                stringResource(if (sure) R.string.efs_restore_confirm else R.string.efs_restore, chosen.size),
                                {
                                    if (!sure) {
                                        sure = true
                                    } else {
                                        val picked = settings.filter { it.path in chosen }
                                        restoring = true
                                        scope.launch {
                                            val failure = modem.efsRestore(picked)
                                            restored = failure ?: ""
                                            restoring = false
                                            sure = false
                                            chosen = emptySet()
                                        }
                                    }
                                },
                                kind = if (sure) ButtonKind.PRIMARY else ButtonKind.OUTLINE, height = 34.dp, enabled = chosen.isNotEmpty() && !busy, loading = restoring,
                            )
                        }
                        restored?.let { outcome ->
                            Text(
                                if (outcome.isEmpty()) stringResource(R.string.efs_restore_done) else stringResource(R.string.modem_forcing_failed, outcome),
                                style = AppType.xs, color = if (outcome.isEmpty()) colors.foreground else colors.destructive,
                            )
                            if (outcome.isEmpty()) {
                                val blocked = restartBlock(modem)
                                RestartStatusLine(restart)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    AppButton(
                                        stringResource(if (restart?.running == true) R.string.modem_restart_waiting else R.string.modem_radio_restart),
                                        { modem.startRestart(0) }, kind = ButtonKind.OUTLINE, height = 34.dp,
                                        enabled = restart?.running != true && blocked == null, loading = restart?.running == true,
                                    )
                                }
                                RestartBlockedLine(blocked)
                            }
                        }
                    }
                }
            }
            if (routine.isNotEmpty()) {
                item {
                    Text(
                        stringResource(if (routineShown) R.string.efs_snapshot_routine_hide else R.string.efs_snapshot_routine_show, routine.size),
                        style = AppType.xs, color = colors.primary,
                        modifier = Modifier.fillMaxWidth().pressable({ routineShown = !routineShown }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
                if (routineShown) items(routine, key = { "r" + it.path }) { change -> ChangeRow(change) { opened = change } }
            }
            item { Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f)) }
        }
        item {
            Text(stringResource(R.string.efs_snapshot_kept, snapshots.size), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 2.dp))
        }
        items(snapshots, key = { it.file.name }) { snapshot ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stamp(snapshot.at), style = AppType.sm, color = colors.foreground)
                    Text(
                        if (deleting == snapshot.file.name) stringResource(R.string.efs_snapshot_delete_hint)
                        else stringResource(R.string.efs_snapshot_files_size, snapshot.files, snapshot.file.length() / 1024),
                        style = AppType.xs, color = if (deleting == snapshot.file.name) colors.destructive else colors.mutedForeground,
                    )
                }
                val asked = deleting == snapshot.file.name
                Box(
                    Modifier.size(34.dp).pressable({
                        if (!asked) {
                            deleting = snapshot.file.name
                        } else {
                            modem.efsSnapshotDelete(snapshot)
                            deleting = null
                            if (comparedWith?.file == snapshot.file) {
                                changes = null
                                comparedWith = null
                            }
                            snapshots = modem.efsSnapshotList()
                        }
                    }, shape = CircleShape, pressedScale = 0.9f).then(if (asked) Modifier.background(colors.destructive.copy(alpha = 0.18f), CircleShape) else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(R.drawable.ic_delete, tint = if (asked) colors.destructive else colors.mutedForeground, size = 18.dp, description = stringResource(if (asked) R.string.efs_snapshot_delete_sure else R.string.efs_snapshot_delete))
                }
                AppButton(stringResource(R.string.efs_snapshot_compare), {
                    deleting = null
                    run {
                        comparedWith = snapshot
                        chosen = emptySet()
                        sure = false
                        restored = null
                        changes = modem.efsCompare(snapshot) { reading = it }
                    }
                }, kind = ButtonKind.OUTLINE, height = 32.dp, enabled = !busy)
            }
        }
        item { PartitionBackupsSection(modem) }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

/**
 * Backup of the [kind] modem's partitions (PartitionBackups), copied whole into a zip (everything the modem keeps about
 * itself, IMEI and calibration included) under `backups` in the logs folder. Restore is manual and only on this phone
 * (README.txt in the zip explains how).
 */
@Composable
internal fun PartitionBackupsSection(modem: ModemMonitor, kind: com.efira.app.modem.qc.BackupKind = com.efira.app.modem.qc.BackupKind.QUALCOMM) {
    val colors = appColors
    val context = LocalContext.current
    val state by modem.partitionBackups.state.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { modem.partitionBackups.refresh() }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
    Text(stringResource(R.string.backup_title), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
    Text(stringResource(when (kind) { com.efira.app.modem.qc.BackupKind.SHANNON -> R.string.backup_note_shannon; com.efira.app.modem.qc.BackupKind.MEDIATEK -> R.string.backup_note_mediatek; else -> R.string.backup_note }), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp))
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(state.part?.let { stringResource(R.string.backup_reading, it) }.orEmpty(), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
        AppButton(stringResource(R.string.backup_take), { modem.partitionBackups.make(kind) }, height = 34.dp, enabled = !state.making, loading = state.making)
    }
    state.error?.let { Problem(stringResource(R.string.modem_forcing_failed, it)) }
    for (backup in state.found.orEmpty()) {
        val asked = deleting == backup.name
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stamp(backup.modified), style = AppType.sm, color = colors.foreground)
                Text(
                    if (asked) stringResource(R.string.efs_snapshot_delete_hint) else "${megabytes(backup.size)} · ${backup.name}",
                    style = AppType.xs, color = if (asked) colors.destructive else colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                Modifier.size(34.dp).pressable({
                    if (!asked) {
                        deleting = backup.name
                    } else {
                        modem.partitionBackups.delete(backup)
                        deleting = null
                    }
                }, shape = CircleShape, pressedScale = 0.9f).then(if (asked) Modifier.background(colors.destructive.copy(alpha = 0.18f), CircleShape) else Modifier),
                contentAlignment = Alignment.Center,
            ) { AppIcon(R.drawable.ic_delete, tint = if (asked) colors.destructive else colors.mutedForeground, size = 18.dp, description = stringResource(R.string.backup_delete)) }
            AppButton(stringResource(R.string.backup_share), {
                deleting = null
                shareBackup(context, modem.partitionBackups, backup)
            }, kind = ButtonKind.OUTLINE, height = 32.dp)
        }
    }
}

@Composable
private fun ChangeRow(change: EfsChange, checked: Boolean = false, onCheck: (() -> Unit)? = null, onOpen: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(onOpen, shape = RectangleShape, pressedScale = 1f).padding(start = if (onCheck != null) 6.dp else 16.dp, end = 16.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onCheck != null) {
            Box(Modifier.size(32.dp).pressable(onCheck, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(16.dp).background(if (checked) colors.primary else colors.foreground.copy(alpha = 0.12f), RoundedCornerShape(4.dp)),
                    contentAlignment = Alignment.Center,
                ) { if (checked) AppIcon(R.drawable.ic_check, tint = colors.background, size = 12.dp) }
            }
        }
        val (mark, tint) = when (change.kind) {
            EfsChange.Kind.ADDED -> "+" to colors.emerald
            EfsChange.Kind.REMOVED -> "−" to colors.destructive
            EfsChange.Kind.CHANGED -> "~" to colors.amber
        }
        Text(mark, style = AppType.smMedium, color = tint, modifier = Modifier.width(18.dp))
        Text(change.path, style = AppType.monoXs, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        val sizes = listOfNotNull(change.before?.size, change.after?.size).joinToString(" → ") { "$it B" }
        Text(sizes, style = AppType.monoXs, color = colors.mutedForeground, modifier = Modifier.padding(start = 6.dp))
    }
}

/** A file's content in a snapshot: text where it is text, else bytes; "none" when the file was absent. */
@Composable
private fun Contents(title: String, copy: EfsFileCopy?) {
    val colors = appColors
    Text(title, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp))
    val bytes = copy?.content
    val text = when {
        copy == null -> stringResource(R.string.efs_snapshot_absent)
        bytes == null -> stringResource(R.string.efs_snapshot_unread, copy.size)
        bytes.isNotEmpty() && bytes.all { it in 9..13 || it in 32..126 } -> String(bytes, Charsets.US_ASCII)
        else -> bytes.asList().chunked(16).joinToString("\n") { line -> line.joinToString(" ") { "%02x".format(it) } }
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).background(colors.foreground.copy(alpha = 0.05f), RoundedCornerShape(10.dp)).padding(10.dp)) {
        Text(text, style = AppType.monoXs, color = colors.foreground)
    }
}

internal fun shareBackup(context: Context, backups: PartitionBackups, backup: PartitionBackup) {
    val send = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, backups.shareUri(backup))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, backup.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** When the backup was made and its size. */
internal fun backupLine(backup: PartitionBackup): String = "${stamp(backup.modified)} · ${megabytes(backup.size)}"

private fun megabytes(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)

private fun stamp(at: Long): String = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(Date(at))
