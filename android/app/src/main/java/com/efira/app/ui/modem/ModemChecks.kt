package com.efira.app.ui.modem

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.modem.DebugArchive
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootFailure
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetDialog
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

/** True when something blocks reading the modem with root: no root, or no modem the helpers support. */
internal fun checksFail(access: RootAccess, problem: RootFailure?, heldByRoot: Boolean = false): Boolean =
    access == RootAccess.NO_SU || access == RootAccess.DENIED || problem?.reason.let {
        // A Pixel's MediaTek modem is locked with root and read without it: the best available.
        it == RootFailure.Reason.NO_HELPER && !heldByRoot || it == RootFailure.Reason.BUSY || it == RootFailure.Reason.LOST
    }

private enum class Mark { PASS, FAIL, WAIT, SKIP }

private class Check(val title: String, val mark: Mark, val status: String, val detail: String? = null)

@Composable
internal fun SourceChecks(services: EfiraApp.Services, source: SourceKind?, slot: Int?, onDismiss: () -> Unit) {
    val modem = services.modem
    var tries by remember { mutableIntStateOf(0) }
    SetDialog(stringResource(R.string.modem_checks_title), null, onDismiss, footer = {
        SetButton(
            stringResource(R.string.modem_check_again),
            {
                modem.recheckRoot()
                tries++
            },
            Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_refresh,
        )
    }) {
        CheckRows(services, source, slot, tries)
    }
}

@Composable
internal fun SourceChecksList(services: EfiraApp.Services, source: SourceKind?, slot: Int?, below: Dp = 0.dp) {
    val modem = services.modem
    val held by modem.forcing.collectAsStateWithLifecycle()
    val state = slot?.let { held[it] }
    val scope = rememberCoroutineScope()
    var clearing by remember { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        CheckRows(services, source, slot, tries)
        SetButton(
            stringResource(R.string.modem_check_again),
            {
                modem.recheckRoot()
                tries++
            },
            Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_refresh,
        )
        if (slot != null && slot >= 0 && state != null) {
            SetButton(
                stringResource(R.string.modem_forcing_clear_all),
                {
                    if (clearing) return@SetButton
                    clearing = true
                    scope.launch {
                        try {
                            modem.force(slot, com.efira.app.modem.ForcingCommand.ClearAll(state))
                        } finally {
                            clearing = false
                        }
                    }
                },
                Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, enabled = !clearing,
            )
        }
        Column { DebugArchiveButton(services, below) }
    }
}

/**
 * Builds the debug archive (with root, system logs too: [DebugArchive]) on [trigger]; the file is saved or shared only
 * on request. Its parts bring their own 8 dp gaps, so the parent Column must have none. [below]: room under the buttons
 * kept in view when they are scrolled to (a floating bar over the page).
 */
@Composable
internal fun DebugArchiveButton(
    services: EfiraApp.Services,
    below: Dp = 0.dp,
    trigger: @Composable (text: String, loading: Boolean, onClick: () -> Unit) -> Unit = { text, loading, onClick ->
        SetButton(text, onClick, Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_bug, loading = loading)
    },
) {
    val context = LocalContext.current
    val colors = appColors
    val scope = rememberCoroutineScope()
    /** The step being collected; null when idle. */
    var making by remember { mutableStateOf<String?>(null) }
    var made by remember { mutableStateOf<DebugArchive.Result?>(null) }
    /** Outcome of the last save (or build), and whether it failed. */
    var note by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val archive = made
        if (uri == null || archive == null) return@rememberLauncherForActivityResult
        scope.launch {
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    val out = context.contentResolver.openOutputStream(uri, "w") ?: throw IOException("the place cannot be written")
                    out.use { stream -> archive.file.inputStream().use { it.copyTo(stream) } }
                }.exceptionOrNull()
            }
            note = if (failure == null) {
                (savedFolder(uri)?.let { context.getString(R.string.debug_archive_saved_in, it) } ?: context.getString(R.string.debug_archive_saved)) to false
            } else {
                context.getString(R.string.debug_archive_save_failed, failure.message ?: failure.javaClass.simpleName) to true
            }
        }
    }

    trigger(
        stringResource(if (making != null) R.string.debug_archive_making else R.string.debug_archive),
        making != null,
        {
            made = null
            note = null
            making = ""
            scope.launch {
                val app = context.applicationContext
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        DebugArchive(app, services.modem).build { step -> making = step }
                    }
                }
                making = null
                result.onSuccess { archive -> made = archive }.onFailure { note = context.getString(R.string.debug_archive_failed, it.message ?: it.javaClass.simpleName) to true }
            }
        },
    )
    Reveal(making?.takeIf { it.isNotEmpty() }) { Text(it, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 2.dp)) }
    Reveal(made) { archive ->
        Column(Modifier.padding(horizontal = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(archive.name, style = AppType.xs, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                (if (archive.size < 1_048_576) "${(archive.size + 1023) / 1024} KB" else String.format(Locale.US, "%.1f MB", archive.size / 1_048_576.0)) + " · " +
                    stringResource(if (archive.root) R.string.debug_archive_root else R.string.debug_archive_no_root),
                style = AppType.xs, color = colors.mutedForeground,
            )
        }
    }
    Reveal(note) { (text, failed) -> Text(text, style = AppType.xs, color = if (failed) colors.destructive else colors.emerald, modifier = Modifier.padding(horizontal = 2.dp)) }
    val buttons = remember { BringIntoViewRequester() }
    val buttonsSize = remember { Kept<IntSize>() }
    val belowPx = with(LocalDensity.current) { below.toPx() }
    LaunchedEffect(made) {
        if (made == null) return@LaunchedEffect
        // After the buttons have expanded: their full height is known and the page can scroll that far.
        delay(REVEAL_MS.toLong())
        val size = buttonsSize.value ?: return@LaunchedEffect
        buttons.bringIntoView(Rect(0f, 0f, size.width.toFloat(), size.height + belowPx))
    }
    Reveal(made, Modifier.bringIntoViewRequester(buttons).onSizeChanged { buttonsSize.value = it }) { archive ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SetButton(stringResource(R.string.debug_archive_save), { saveAs.launch(archive.name) }, Modifier.weight(1f), kind = BtnKind.OUTLINE, icon = R.drawable.ic_floppy)
            SetButton(stringResource(R.string.debug_archive_share), { shareArchive(context, archive) }, Modifier.weight(1f), kind = BtnKind.OUTLINE, icon = R.drawable.ic_share)
        }
    }
}

private const val REVEAL_MS = 220

/** A value kept across recompositions without being state: reading it triggers nothing. */
private class Kept<T : Any> {
    var value: T? = null
}

/** [content] of [value] 8 dp below the previous part, expanding and fading in while [value] is set, collapsing when it is null. */
@Composable
private fun <T : Any> Reveal(value: T?, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    val kept = remember { Kept<T>() }
    if (value != null) kept.value = value
    val shown = kept.value
    AnimatedVisibility(
        value != null,
        enter = expandVertically(tween(REVEAL_MS), expandFrom = Alignment.Top) + fadeIn(tween(REVEAL_MS)),
        exit = shrinkVertically(tween(REVEAL_MS), shrinkTowards = Alignment.Top) + fadeOut(tween(REVEAL_MS)),
    ) {
        if (shown != null) Box(modifier.padding(top = 8.dp)) { content(shown) }
    }
}

private fun shareArchive(context: Context, archive: DebugArchive.Result) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", archive.file)
    val send = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, archive.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** A saved document's folder in readable form ("Download", "Documents/logs"), when the provider exposes it. */
private fun savedFolder(uri: Uri): String? {
    val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull().orEmpty()
    id.substringAfter(':', "").takeIf { '/' in it }?.let { path ->
        return path.removePrefix("/storage/emulated/0/").substringBeforeLast('/').ifEmpty { null }
    }
    // The Downloads provider names its documents by number only.
    return if (uri.authority == "com.android.providers.downloads.documents") "Download" else null
}

/**
 * Prerequisite checks: root, a modem the helpers support (Qualcomm QMI and DIAG, Shannon's diagnostic monitor), and
 * forcing; each passed, failed, running, or skipped after an earlier failure. Forcing is checked by reading the lock
 * state only. Each increment of [tries] requests root again and re-detects the modem.
 */
@Composable
private fun CheckRows(services: EfiraApp.Services, source: SourceKind?, slot: Int?, tries: Int) {
    val modem = services.modem
    val access by modem.rootAccess.collectAsStateWithLifecycle()
    val problem by modem.rootProblem.collectAsStateWithLifecycle()
    val held by modem.forcing.collectAsStateWithLifecycle()
    var forcingError by remember { mutableStateOf<String?>(null) }
    // Forcing is read wherever the app can lock the modem (MediaTek too, whose log isn't decoded yet); without root
    // through Shizuku once connected (the modem page connects when access was granted before). A helper lost or taken
    // by another app keeps forcing on root (as ModemMonitor.forcingViaShizuku), naming the app.
    val helperOnly = access == RootAccess.GRANTED && problem?.reason.let { it == RootFailure.Reason.BUSY || it == RootFailure.Reason.LOST }
    val rooted = modem.forcibleWithRoot(source) || helperOnly
    val shizuku by modem.shizuku.status.collectAsStateWithLifecycle()
    val viaShizuku = source != null && !rooted
    val shizukuReady = viaShizuku && shizuku.phase == com.efira.app.modem.shizuku.ShizukuForcing.Phase.READY
    LaunchedEffect(rooted, shizukuReady, slot, tries) {
        forcingError = null
        if (!(rooted || shizukuReady) || slot == null || slot < 0 || slot in held) return@LaunchedEffect
        val result = modem.force(slot)
        if (result.state == null) forcingError = result.error ?: "—"
    }

    val waiting = stringResource(R.string.modem_check_waiting)
    val skipped = stringResource(R.string.modem_check_skipped)
    val root = when (access) {
        RootAccess.GRANTED -> Check(stringResource(R.string.modem_check_root), Mark.PASS, stringResource(R.string.modem_check_root_granted))
        RootAccess.DENIED -> Check(stringResource(R.string.modem_check_root), Mark.FAIL, stringResource(R.string.modem_check_root_denied))
        RootAccess.NO_SU -> Check(stringResource(R.string.modem_check_root), Mark.FAIL, stringResource(R.string.modem_check_root_none))
        RootAccess.UNKNOWN -> Check(stringResource(R.string.modem_check_root), Mark.WAIT, waiting)
    }
    val modemTitle = stringResource(R.string.modem_check_modem)
    val found = when {
        // Without root, the shell-user data (carriers, sessions, events) comes with the cells.
        source == SourceKind.SHIZUKU -> Check(modemTitle, Mark.PASS, stringResource(R.string.modem_source_shizuku), modem.shellStatus)
        // A Pixel's MediaTek modem: locked with root, read without it.
        modem.heldByRoot -> Check(modemTitle, Mark.PASS, "MediaTek · Not tested", problem?.message)
        access != RootAccess.GRANTED -> Check(modemTitle, Mark.SKIP, skipped)
        source == SourceKind.QUALCOMM -> Check(modemTitle, Mark.PASS, "Qualcomm", modem.diagProblem?.let { "DIAG: $it" })
        source == SourceKind.SHANNON -> Check(modemTitle, Mark.PASS, "Shannon (Exynos)", modem.shannonFirmware)
        // Only Helio via MediaTek's md_monitor is tested (Helio A22, MT6761).
        source == SourceKind.MEDIATEK -> modem.mediatekStatus.let { status ->
            Check(
                modemTitle, Mark.PASS, if (status?.mode == "monitor") "MediaTek" else "MediaTek · Not tested",
                status?.let { it.error.ifEmpty { if (it.mode == "monitor") "md_monitor · EM ${it.engineering}, signalling ${it.signalling}" else "log ${it.mode}, ${it.bytes} B" } },
            )
        }
        problem?.reason == RootFailure.Reason.NO_HELPER -> Check(modemTitle, Mark.FAIL, stringResource(R.string.modem_check_modem_none), problem?.message)
        problem?.reason == RootFailure.Reason.BUSY -> Check(modemTitle, Mark.FAIL, stringResource(R.string.modem_check_modem_busy), problem?.message)
        problem?.reason == RootFailure.Reason.LOST -> Check(modemTitle, Mark.WAIT, stringResource(R.string.modem_check_modem_lost), problem?.message)
        else -> Check(modemTitle, Mark.WAIT, waiting)
    }
    val forcingTitle = stringResource(R.string.modem_check_forcing)
    val state = slot?.let { held[it] }
    val forcing = when {
        viaShizuku && !shizukuReady -> when (shizuku.phase) {
            com.efira.app.modem.shizuku.ShizukuForcing.Phase.IDLE, com.efira.app.modem.shizuku.ShizukuForcing.Phase.CONNECTING -> Check(forcingTitle, Mark.WAIT, waiting)
            else -> Check(
                forcingTitle, Mark.FAIL, stringResource(R.string.modem_check_forcing_failed),
                shizuku.detail ?: stringResource(
                    when (shizuku.phase) {
                        com.efira.app.modem.shizuku.ShizukuForcing.Phase.UNSUPPORTED -> R.string.shizuku_unsupported
                        com.efira.app.modem.shizuku.ShizukuForcing.Phase.NOT_INSTALLED -> R.string.shizuku_not_installed
                        com.efira.app.modem.shizuku.ShizukuForcing.Phase.NOT_RUNNING -> R.string.shizuku_not_running
                        else -> R.string.shizuku_not_allowed
                    },
                ),
            )
        }
        !(rooted || shizukuReady) || slot == null || slot < 0 -> Check(forcingTitle, Mark.SKIP, skipped)
        state != null -> Check(forcingTitle, Mark.PASS, stringResource(R.string.modem_check_forcing_ok), listOfNotNull(state.via, state.summary().ifEmpty { null }).joinToString(" · ").ifEmpty { null })
        forcingError != null -> Check(forcingTitle, Mark.FAIL, stringResource(R.string.modem_check_forcing_failed), forcingError)
        else -> Check(forcingTitle, Mark.WAIT, waiting)
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        for (check in listOf(root, found, forcing)) CheckRow(check)
    }
}

@Composable
private fun CheckRow(check: Check) {
    val colors = appColors
    val tint = when (check.mark) {
        Mark.PASS -> colors.emerald
        Mark.FAIL -> colors.destructive
        Mark.WAIT, Mark.SKIP -> colors.mutedForeground
    }
    Row(verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 1.dp, end = 10.dp).size(18.dp), contentAlignment = Alignment.Center) {
            when (check.mark) {
                Mark.PASS -> AppIcon(R.drawable.ic_check_circle, tint = tint, size = 18.dp)
                Mark.FAIL -> AppIcon(R.drawable.ic_cancel_circle, tint = tint, size = 18.dp)
                Mark.SKIP -> AppIcon(R.drawable.ic_dashed_circle, tint = tint, size = 18.dp)
                Mark.WAIT -> Spinner(tint)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(check.title, style = AppType.smMedium, color = colors.foreground)
            Text(check.status, style = AppType.sm, color = tint)
            check.detail?.let { Text(it, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 2.dp)) }
        }
    }
}
