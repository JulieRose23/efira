package com.efira.app.ui.files

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.CellFiles
import com.efira.app.core.CellTech
import com.efira.app.core.CollectedCell
import com.efira.app.core.TooManyRows
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.log.LogSweep
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.filters.ToggleChip
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.settings.SettingsGroup
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.SwitchRow
import com.efira.app.ui.settings.plain
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.io.IOException
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Cell file actions: add a file (picker, then its sheet), save the template, open an added file, show the format or what was collected. */
@Stable
class FileActions internal constructor(
    val add: () -> Unit,
    val template: () -> Unit,
    val open: (CellFiles.Entry) -> Unit,
    val format: () -> Unit,
    /** The collected cells. */
    val collected: () -> Unit,
)

/**
 * Hosts the file pickers and sheets behind [FileActions]. [onShow]: show a file on the map; [onAdded]: a file was just
 * added (defaults to [onShow]; settings keep it in their list instead). [onCollected]: show a collected cell's site on the
 * map, or the way to put it there. [onLeave]: the caller's menu closes as a picker or sheet opens.
 */
@Composable
fun rememberFileActions(
    files: CellFiles,
    sweep: LogSweep,
    onShow: (CellFiles.Entry) -> Unit,
    onCollected: (CollectedCell) -> Unit,
    onLeave: () -> Unit,
    onAdded: (CellFiles.Entry) -> Unit = onShow,
): FileActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sheet by remember { mutableStateOf<FileSheet?>(null) }
    var formatOpen by remember { mutableStateOf(false) }
    var collectedOpen by remember { mutableStateOf(false) }
    val show by rememberUpdatedState(onShow)
    val onAddedNow by rememberUpdatedState(onAdded)
    val leave by rememberUpdatedState(onLeave)
    // The file being read; a million rows take seconds, so the sheet can be closed meanwhile.
    var reading by remember { mutableStateOf<Job?>(null) }
    suspend fun readInto(opening: FileSheet.Reading, read: suspend ((Float) -> Unit) -> CellFiles.Pending) {
        sheet = try {
            FileSheet.New(read { opening.share = it })
        } catch (failure: TooManyRows) {
            FileSheet.Failed(context.getString(R.string.file_too_many, NumberFormat.getIntegerInstance().format(failure.rows)))
        } catch (failure: IOException) {
            FileSheet.Failed(failure.message.orEmpty())
        } catch (failure: SecurityException) {
            FileSheet.Failed(failure.message.orEmpty())
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val opening = FileSheet.Reading()
        sheet = opening
        reading = scope.launch { readInto(opening) { files.read(uri, it) } }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(CellFiles.TEMPLATE.toByteArray()) } }.isSuccess
            }
            if (saved) Toast.makeText(context, R.string.files_template_saved, Toast.LENGTH_SHORT).show()
        }
    }
    val actions = remember(files) {
        FileActions(
            add = {
                leave()
                pick.launch(arrayOf("*/*"))
            },
            template = {
                leave()
                save.launch(TEMPLATE_NAME)
            },
            open = { entry ->
                leave()
                sheet = FileSheet.Kept(entry)
            },
            format = {
                leave()
                formatOpen = true
            },
            collected = {
                leave()
                collectedOpen = true
            },
        )
    }
    // An added file's sheet opened while the file is still being parsed gets its sites once they are there.
    val added by files.files.collectAsStateWithLifecycle()
    val saveCopy = rememberSaveCopy(files)
    LaunchedEffect(added) {
        val open = sheet as? FileSheet.Kept ?: return@LaunchedEffect
        added.firstOrNull { it.id == open.entry.id && it !== open.entry }?.let { sheet = FileSheet.Kept(it) }
    }
    CellFileSheet(
        sheet,
        onDismiss = {
            reading?.cancel()
            (sheet as? FileSheet.New)?.let { files.discard(it.pending) }
            sheet = null
        },
        onNetwork = { network ->
            (sheet as? FileSheet.New)?.let { old ->
                reading?.cancel()
                reading = scope.launch {
                    val opening = FileSheet.Reading()
                    // Most files are read again before this shows.
                    val late = launch {
                        delay(READ_AGAIN_MS)
                        sheet = opening
                    }
                    readInto(opening) { files.withNetwork(old.pending, network, it) }
                    late.cancel()
                }
            }
        },
        onAdd = {
            (sheet as? FileSheet.New)?.let { pending ->
                reading?.cancel()
                scope.launch {
                    val entry = files.add(pending.pending)
                    sheet = null
                    onAddedNow(entry)
                }
            }
        },
        onShow = {
            (sheet as? FileSheet.Kept)?.let { kept ->
                sheet = null
                if (!kept.entry.enabled) files.setEnabled(kept.entry.id, true)
                show(kept.entry)
            }
        },
        onSave = { (sheet as? FileSheet.Kept)?.let { saveCopy(it.entry) } },
        onDelete = {
            (sheet as? FileSheet.Kept)?.let { kept ->
                sheet = null
                files.remove(kept.entry.id)
            }
        },
        onLook = files::setLook,
    )
    FileFormatSheet(
        formatOpen,
        onDismiss = { formatOpen = false },
        onTemplate = {
            formatOpen = false
            save.launch(TEMPLATE_NAME)
        },
    )
    CollectedSheet(
        collectedOpen, files, sweep,
        onOpen = {
            collectedOpen = false
            onCollected(it)
        },
        onDismiss = { collectedOpen = false },
    )
    return actions
}

private const val TEMPLATE_NAME = "efira-cells.csv"

/** The technology chips coming and going with the files that are on, as the network legend. */
private val TECHS_IN = fadeIn(tween(200)) + expandVertically(tween(220))
private val TECHS_OUT = fadeOut(tween(140)) + shrinkVertically(tween(200))

/** The looks button coming and going, ms. */
private const val LOOKS_MS = 180

/** How long a file read again for another network keeps the old sheet before the progress shows. */
private const val READ_AGAIN_MS = 200L

@Composable
fun FilesMenuSection(files: CellFiles, actions: FileActions) {
    val colors = appColors
    val kept by files.layers.collectAsStateWithLifecycle()
    val techs by files.techs.collectAsStateWithLifecycle()
    val count = remember { NumberFormat.getIntegerInstance() }
    // The legend's looks button stands in the title row, where it takes no line of its own.
    var choosing by remember { mutableStateOf(false) }
    val legend = hasLegend(kept)
    LaunchedEffect(legend) { if (!legend) choosing = false }
    Column(Modifier.widthIn(max = 300.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.files_menu_title).uppercase(), style = AppType.px10.copy(fontWeight = FontWeight(600), letterSpacing = 0.25.sp),
                color = colors.mutedForeground, modifier = Modifier.weight(1f),
            )
            AnimatedVisibility(legend, enter = fadeIn(tween(LOOKS_MS)) + scaleIn(tween(LOOKS_MS), initialScale = 0.6f), exit = fadeOut(tween(LOOKS_MS)) + scaleOut(tween(LOOKS_MS), targetScale = 0.6f)) {
                LooksButton(choosing, { choosing = !choosing })
            }
            Box(Modifier.size(32.dp).pressable(actions.format, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_help_circle, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.files_format))
            }
        }
        if (kept.isEmpty()) {
            Text(stringResource(R.string.files_empty), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 6.dp))
        }
        for (entry in kept) {
            val own = entry.id == FileCellIndex.OWN
            val toggle = { if (own) files.setCollectedShown(!entry.enabled) else files.setEnabled(entry.id, !entry.enabled) }
            Row(
                Modifier.fillMaxWidth().height(44.dp).pressable(toggle, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f)
                    .padding(start = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NetworkMarks(entry.data?.networks, size = 13.dp)
                Text(entry.name, style = AppType.sm, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(entry.data?.sites?.size?.let(count::format) ?: if (entry.failed) "—" else "…", style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground)
                AppSwitch(entry.enabled, onToggle = toggle)
                Box(Modifier.size(32.dp).pressable({ if (own) actions.collected() else actions.open(entry) }, shape = RoundedCornerShape(6.dp), pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_more, tint = colors.mutedForeground, size = 16.dp)
                }
            }
        }
        // Technology filter: a site with any selected technology is shown. Only while a file is on, as the legend.
        if (kept.isNotEmpty()) {
            AnimatedVisibility(kept.any { it.enabled }, enter = TECHS_IN, exit = TECHS_OUT) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (tech in CellTech.entries) {
                        val on = techs and tech.bit != 0
                        ToggleChip(on, tech.generation, { files.setTechs(techs xor tech.bit) }, Modifier.weight(1f))
                    }
                }
            }
            NetworkLegend(files, kept, Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), choosing = choosing)
        }
        AnimatedVisibility(kept.anyAzimuths()) {
            val azimuths by files.azimuths.collectAsStateWithLifecycle()
            val toggle = { files.setAzimuths(!azimuths) }
            Row(
                Modifier.fillMaxWidth().height(44.dp).pressable(toggle, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.files_azimuths), style = AppType.sm, color = colors.foreground, maxLines = 1, modifier = Modifier.weight(1f))
                AppSwitch(azimuths, onToggle = toggle)
            }
        }
        MenuLink(R.drawable.ic_add, stringResource(R.string.files_add), actions.add)
        MenuLink(R.drawable.ic_download, stringResource(R.string.files_template), actions.template)
    }
}

/** Whether a file that is on says where antennas look. */
private fun List<CellFiles.Entry>.anyAzimuths(): Boolean = any { it.enabled && it.data?.table?.hasAzimuths == true }

/**
 * Cell files in settings; [onShow] opens the map with the file in view, [onCollected] with a collected cell's site. [below]:
 * the room for the floating bar.
 */
@Composable
fun FilesSettingsGroup(files: CellFiles, sweep: LogSweep, onShow: (CellFiles.Entry) -> Unit, onCollected: (CollectedCell) -> Unit, below: Dp) {
    val colors = appColors
    val actions = rememberFileActions(files, sweep, onShow = onShow, onCollected = onCollected, onLeave = {}, onAdded = {})
    val kept by files.files.collectAsStateWithLifecycle()
    val layers by files.layers.collectAsStateWithLifecycle()
    val techs by files.techs.collectAsStateWithLifecycle()
    val count = remember { NumberFormat.getIntegerInstance() }
    SettingsGroup(stringResource(R.string.files_menu_title)) {
        for (entry in kept) {
            val toggle = { files.setEnabled(entry.id, !entry.enabled) }
            Row(
                Modifier.fillMaxWidth().pressable(toggle, shape = RectangleShape, pressedScale = 1f)
                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NetworkMarks(entry.data?.networks, size = 15.dp)
                Text(entry.name, style = AppType.smMedium, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(entry.data?.sites?.size?.let(count::format) ?: if (entry.failed) "—" else "…", style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground)
                AppSwitch(entry.enabled, onToggle = toggle)
                Box(Modifier.size(36.dp).pressable({ actions.open(entry) }, shape = RoundedCornerShape(8.dp), pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_more, tint = colors.mutedForeground, size = 18.dp)
                }
            }
        }
        // Technology filter: a site with any selected technology is shown. Only while a file is on, as the legend.
        if (layers.isNotEmpty()) {
            AnimatedVisibility(layers.any { it.enabled }, enter = TECHS_IN, exit = TECHS_OUT) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (tech in CellTech.entries) {
                        val on = techs and tech.bit != 0
                        ToggleChip(on, tech.generation, { files.setTechs(techs xor tech.bit) }, Modifier.weight(1f).height(28.dp))
                    }
                }
            }
            NetworkLegend(files, layers, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), below)
        }
        AnimatedVisibility(kept.anyAzimuths()) {
            val azimuths by files.azimuths.collectAsStateWithLifecycle()
            SwitchRow(stringResource(R.string.files_azimuths), stringResource(R.string.files_azimuths_hint), azimuths) { files.setAzimuths(it) }
        }
        val collecting by files.collecting.collectAsStateWithLifecycle()
        val collected by files.collected.collectAsStateWithLifecycle()
        SwitchRow(stringResource(R.string.files_collect), stringResource(R.string.files_collect_hint), collecting) { files.setCollecting(it) }
        AnimatedVisibility(collecting || collected.isNotEmpty()) {
            val index by files.index.collectAsStateWithLifecycle()
            SettingsRow(
                stringResource(R.string.files_collected), plain(collectedSummary(collected, remember(index) { index.collected.associateBy { it.cell.key } })),
                onClick = actions.collected,
            ) { AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp) }
        }
        SettingsRow(
            stringResource(R.string.files_add), icon = R.drawable.ic_add, onClick = actions.add,
            trailing = {
                RowIconButton(R.drawable.ic_download, stringResource(R.string.files_template), actions.template)
                RowIconButton(R.drawable.ic_help_circle, stringResource(R.string.files_format), actions.format)
            },
        )
    }
}

/** Icon-only row button; [description] is for TalkBack. */
@Composable
private fun RowIconButton(icon: Int, description: String, onClick: () -> Unit) {
    Box(Modifier.size(36.dp).pressable(onClick, shape = RoundedCornerShape(8.dp), pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = appColors.mutedForeground, size = 18.dp, description = description)
    }
}

@Composable
private fun MenuLink(icon: Int, text: String, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().height(44.dp).pressable(onClick, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppIcon(icon, tint = colors.foreground, size = 16.dp)
        Text(text, style = AppType.sm, color = colors.foreground, maxLines = 1)
    }
}
