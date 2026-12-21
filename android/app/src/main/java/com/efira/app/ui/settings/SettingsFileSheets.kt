package com.efira.app.ui.settings

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.core.CellFiles
import com.efira.app.core.SettingsFile
import com.efira.app.core.SettingsFile.Part
import com.efira.app.links.ShareLink
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.speedtest.openSentScripts
import com.efira.app.ui.speedtest.readText
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Exports the app's settings ([SettingsFile]) to a file or a share, imports such a file, and resets to the state before
 * the last change or to defaults. Each part is picked separately.
 */
@Composable
internal fun BackupGroup(services: EfiraApp.Services) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    var resetting by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) { readText(context, uri) }
            val file = text?.let(SettingsFile::parse)
            when {
                file != null -> SettingsFile.incoming.value = file
                // A scripts-only share is added to the scripts, not applied as settings.
                text != null && openSentScripts(services.scripts, text) -> Unit
                else -> Toast.makeText(context, R.string.settings_file_file_bad, Toast.LENGTH_LONG).show()
            }
        }
    }
    SettingsGroup(stringResource(R.string.settings_file_title)) {
        SettingsRow(stringResource(R.string.settings_file_export), plain(stringResource(R.string.settings_file_export_hint)), onClick = { exporting = true }, icon = R.drawable.ic_upload)
        SettingsRow(
            stringResource(R.string.settings_file_import), plain(stringResource(R.string.settings_file_import_hint)), icon = R.drawable.ic_download,
            onClick = { runCatching { pick.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")) } },
        )
        SettingsRow(stringResource(R.string.settings_file_reset), plain(stringResource(R.string.settings_file_reset_hint)), onClick = { resetting = true }, icon = R.drawable.ic_undo)
    }
    ExportSheet(exporting, { exporting = false }, services)
    ResetSheet(resetting, { resetting = false }, services)
}

private val Part.title: Int
    get() = when (this) {
        Part.CUSTOMIZATION -> R.string.settings_file_part_customization
        Part.SETTINGS -> R.string.settings_file_part_settings
        Part.FORCING -> R.string.settings_file_part_forcing
        Part.SPEEDTEST -> R.string.settings_file_part_speedtest
        Part.SCRIPTS -> R.string.settings_file_part_scripts
    }

private val Part.hint: Int
    get() = when (this) {
        Part.CUSTOMIZATION -> R.string.settings_file_part_customization_hint
        Part.SETTINGS -> R.string.settings_file_part_settings_hint
        Part.FORCING -> R.string.settings_file_part_forcing_hint
        Part.SPEEDTEST -> R.string.settings_file_part_speedtest_hint
        Part.SCRIPTS -> R.string.settings_file_part_scripts_hint
    }

@Composable
private fun partHint(part: Part, file: SettingsFile.Parsed): String {
    val count = file.count(part)
    val counted = when (part) {
        Part.FORCING -> pluralStringResource(R.plurals.settings_file_templates, count, count)
        Part.SPEEDTEST -> if (count > 0) pluralStringResource(R.plurals.settings_file_servers, count, count) else null
        Part.SCRIPTS -> pluralStringResource(R.plurals.settings_file_scripts, count, count)
        else -> null
    }
    return listOfNotNull(stringResource(part.hint), counted).joinToString(" · ")
}

@Composable
private fun PartRows(file: SettingsFile.Parsed, picked: Set<Part>, onPick: (Set<Part>) -> Unit) {
    CardRows {
        for (part in Part.entries) {
            if (part !in file.parts) continue
            SwitchRow(stringResource(part.title), partHint(part, file), part in picked) { on -> onPick(if (on) picked + part else picked - part) }
        }
    }
}

@Composable
private fun SheetHead(title: String, line: String?) {
    val colors = appColors
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp)) {
        Text(title, style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground)
        if (line != null) Text(line, style = AppType.xs, color = colors.mutedForeground)
    }
    Hairline(colors.border)
}

@Composable
private fun ExportSheet(visible: Boolean, onDismiss: () -> Unit, services: EfiraApp.Services) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Re-read each time the sheet opens.
    var current by remember { mutableStateOf<SettingsFile.Parsed?>(null) }
    var picked by remember { mutableStateOf(Part.entries.toSet()) }
    var failure by remember { mutableStateOf<String?>(null) }
    var linking by remember { mutableStateOf(false) }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        failure = null
        current = withContext(Dispatchers.IO) { SettingsFile.parse(SettingsFile.write(context, services.settings, Part.entries.toSet())) }
        picked = current?.parts?.keys.orEmpty()
    }
    fun text() = SettingsFile.write(context, services.settings, picked)
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val done = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text().toByteArray()) } ?: error("no file") }
            }
            done.onSuccess {
                Toast.makeText(context, R.string.settings_file_saved, Toast.LENGTH_SHORT).show()
                onDismiss()
            }.onFailure { failure = context.getString(R.string.settings_file_failed, it.message ?: it.javaClass.simpleName) }
        }
    }

    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        SheetHead(stringResource(R.string.settings_file_export), stringResource(R.string.settings_file_export_line))
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 12.dp)) {
            val file = current
            if (file == null) {
                Spinner(colors.mutedForeground)
            } else {
                PartRows(file, picked) { picked = it }
            }
            failure?.let { Text(it, style = AppType.xs, color = colors.destructive, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) }
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SetButton(
                    stringResource(R.string.settings_file_save), { runCatching { save.launch(SettingsFile.fileName()) } }, Modifier.weight(1f),
                    kind = BtnKind.PRIMARY, icon = R.drawable.ic_download, enabled = file != null && picked.isNotEmpty(),
                )
                SetButton(
                    stringResource(R.string.settings_file_share),
                    {
                        failure = null
                        scope.launch {
                            runCatching { share(context, withContext(Dispatchers.IO) { text() }) }
                                .onSuccess { onDismiss() }
                                .onFailure { failure = context.getString(R.string.settings_file_failed, it.message ?: it.javaClass.simpleName) }
                        }
                    },
                    Modifier.weight(1f), icon = R.drawable.ic_share, enabled = file != null && picked.isNotEmpty(),
                )
            }
            // An efira.app link; Efira on another phone asks before applying it.
            SetButton(
                stringResource(R.string.settings_file_link),
                {
                    failure = null
                    linking = true
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { ShareLink.upload(text()) } }
                            .onSuccess { link ->
                                shareLink(context, link, context.getString(R.string.settings_file_link))
                                onDismiss()
                            }
                            .onFailure { failure = context.getString(R.string.settings_file_link_failed, it.message ?: it.javaClass.simpleName) }
                        linking = false
                    }
                },
                Modifier.fillMaxWidth().padding(top = 8.dp), icon = R.drawable.ic_link, loading = linking, enabled = file != null && picked.isNotEmpty(),
            )
            Text(stringResource(R.string.settings_file_link_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
        }
    }
}

/** Shares [text] as a file through the system share sheet. */
private fun share(context: Context, text: String) {
    val dir = File(context.cacheDir, "share").apply { mkdirs() }
    val file = File(dir, SettingsFile.fileName()).apply { writeText(text) }
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND).setType("application/json")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, file.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        .also { it.clipData = ClipData.newRawUri(file.name, uri) }
    context.startActivity(Intent.createChooser(send, context.getString(R.string.settings_file_share)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/**
 * Confirms an incoming settings file ([SettingsFile.incoming]: picked here, opened from another app, or an efira.app
 * link) over any page, with what each part would change ([SettingsFile.changes]). Parts that change nothing start off.
 * Applying restarts the app, so it is blocked while a speed test or script runs.
 */
@Composable
internal fun ImportSheet(services: EfiraApp.Services) {
    val colors = appColors
    val context = LocalContext.current
    val incoming by SettingsFile.incoming.collectAsStateWithLifecycle()
    // Kept while the sheet slides away, so it doesn't go blank.
    val last = remember { mutableStateOf<SettingsFile.Parsed?>(null) }
    incoming?.let { last.value = it }
    var changes by remember(incoming) { mutableStateOf<Map<Part, Set<String>>?>(null) }
    var picked by remember(incoming) { mutableStateOf(emptySet<Part>()) }
    LaunchedEffect(incoming) {
        val file = incoming ?: return@LaunchedEffect
        val found = withContext(Dispatchers.IO) { SettingsFile.changes(context, services.settings, file) }
        changes = found
        picked = found.filterValues { it.isNotEmpty() }.keys
    }
    val testing by services.speedTests.state.collectAsStateWithLifecycle()
    val scripting by services.scripts.state.collectAsStateWithLifecycle()
    val ownScripts by services.scripts.scripts.collectAsStateWithLifecycle()
    val busy = testing.running || scripting.running

    GlassModalSheet(incoming != null, { SettingsFile.incoming.value = null }, cornerRadius = 14.dp) {
        val file = last.value ?: return@GlassModalSheet
        if (file.before != null) {
            // The backup taken before the last change: show when it was set, not where it was made.
            SheetHead(stringResource(R.string.settings_file_before_title), keptLine(file))
        } else {
            val made = file.made?.let { DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH) }
            val line = listOfNotNull(file.device, file.app, made).joinToString(" · ").ifEmpty { null }
            SheetHead(stringResource(R.string.settings_file_apply_title), line)
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 12.dp)) {
            val found = changes
            if (found == null) {
                Spinner(colors.mutedForeground)
            } else {
                CardRows {
                    for (part in Part.entries) {
                        val keys = found[part] ?: continue
                        val hint = if (keys.isEmpty()) stringResource(R.string.settings_file_no_changes) else affects(part, keys, file, ownScripts.size)
                        SwitchRow(stringResource(part.title), hint, part in picked, enabled = keys.isNotEmpty()) { on -> picked = if (on) picked + part else picked - part }
                    }
                }
            }
            val same = found != null && found.values.all { it.isEmpty() }
            Text(
                stringResource(
                    when {
                        same -> R.string.settings_file_all_same
                        busy -> R.string.settings_file_import_busy
                        else -> R.string.settings_file_import_note
                    },
                ),
                style = AppType.xs, color = if (busy && !same) colors.amber else colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp),
            )
            SetButton(
                stringResource(if (file.before != null) R.string.settings_file_before_go else R.string.settings_file_apply_go),
                { SettingsFile.apply(context, services.settings, file, picked) },
                Modifier.fillMaxWidth().padding(top = 14.dp),
                kind = BtnKind.PRIMARY, icon = if (file.before != null) R.drawable.ic_undo else R.drawable.ic_download, enabled = picked.isNotEmpty() && !busy,
            )
        }
    }
}

/**
 * Restores the state before the last import or reset ([SettingsFile.before], through the import sheet so the changes
 * are shown), or resets the picked parts to defaults. Every part with something set starts picked, templates, servers
 * and scripts included; logs, cell files and modem backups stay. Blocked while a speed test or script runs, as the
 * restart would end it.
 */
@Composable
private fun ResetSheet(visible: Boolean, onDismiss: () -> Unit, services: EfiraApp.Services) {
    val colors = appColors
    val context = LocalContext.current
    // Read again each time the sheet opens, and kept while it goes away.
    var kept by remember { mutableStateOf<SettingsFile.Parsed?>(null) }
    var now by remember { mutableStateOf<SettingsFile.Parsed?>(null) }
    var set by remember { mutableStateOf<Map<Part, Set<String>>?>(null) }
    var picked by remember { mutableStateOf(emptySet<Part>()) }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        val read = withContext(Dispatchers.IO) {
            Triple(
                SettingsFile.before(context),
                SettingsFile.parse(SettingsFile.write(context, services.settings, Part.entries.toSet())),
                SettingsFile.changes(context, services.settings, SettingsFile.defaults),
            )
        }
        kept = read.first
        now = read.second
        set = read.third
        picked = read.third.filterValues { it.isNotEmpty() }.keys
    }
    val testing by services.speedTests.state.collectAsStateWithLifecycle()
    val scripting by services.scripts.state.collectAsStateWithLifecycle()
    val busy = testing.running || scripting.running

    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        SheetHead(stringResource(R.string.settings_file_reset), stringResource(R.string.settings_file_reset_line))
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 12.dp)) {
            val found = set
            if (found == null) {
                Spinner(colors.mutedForeground)
                return@Column
            }
            kept?.let { copy ->
                CardRows {
                    SettingsRow(
                        stringResource(R.string.settings_file_before), plain(keptLine(copy)), icon = R.drawable.ic_history,
                        onClick = {
                            onDismiss()
                            SettingsFile.incoming.value = copy
                        },
                    )
                }
                Text(stringResource(R.string.settings_file_or_defaults), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp, bottom = 8.dp))
            }
            CardRows {
                for (part in Part.entries) {
                    val keys = found[part] ?: continue
                    val hint = if (keys.isEmpty()) stringResource(R.string.settings_file_already_default) else resets(part, keys, now)
                    SwitchRow(stringResource(part.title), hint, part in picked, enabled = keys.isNotEmpty()) { on -> picked = if (on) picked + part else picked - part }
                }
            }
            val none = found.values.all { it.isEmpty() }
            Text(
                stringResource(
                    when {
                        none -> R.string.settings_file_all_default
                        busy -> R.string.settings_file_reset_busy
                        else -> R.string.settings_file_reset_note
                    },
                ),
                style = AppType.xs, color = if (busy && !none) colors.amber else colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp),
            )
            SetButton(
                stringResource(R.string.settings_file_reset_go),
                { SettingsFile.reset(context, services.settings, picked) },
                Modifier.fillMaxWidth().padding(top = 14.dp),
                kind = BtnKind.PRIMARY, icon = R.drawable.ic_undo, enabled = picked.isNotEmpty() && !busy,
            )
        }
    }
}

/** Until when the kept backup was in effect, and which change replaced it. */
@Composable
private fun keptLine(copy: SettingsFile.Parsed): String {
    val context = LocalContext.current
    val made = copy.made?.let { DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH) }.orEmpty()
    return stringResource(
        when (copy.before) {
            SettingsFile.Before.RESET -> R.string.settings_file_before_reset
            SettingsFile.Before.RESTORE -> R.string.settings_file_before_restore
            else -> R.string.settings_file_before_import
        },
        made,
    )
}

/** What resetting [part] to defaults removes: the areas set, or the templates, servers and scripts. */
@Composable
private fun resets(part: Part, keys: Set<String>, now: SettingsFile.Parsed?): String {
    val count = now?.count(part) ?: 0
    val names = now?.names(part).orEmpty().takeIf { it.isNotEmpty() }?.let { ": " + it.joinToString(", ") }.orEmpty()
    return when (part) {
        Part.FORCING -> pluralStringResource(R.plurals.settings_file_templates, count, count) + names + " · " + stringResource(R.string.settings_file_reset_starters)
        Part.SCRIPTS -> if (count > 0) pluralStringResource(R.plurals.settings_file_reset_scripts, count, count) + names else stringResource(part.hint)
        else -> affects(part, keys, now ?: SettingsFile.defaults, 0)
    }
}

/**
 * What [part] of a settings file would change here: the areas of its changed keys (customization sections, settings
 * groups, per-SIM settings), or the scripts, templates and servers it replaces.
 */
@Composable
private fun affects(part: Part, keys: Set<String>, file: SettingsFile.Parsed, ownScripts: Int): String {
    val names = keys.map { it.substringAfter('/') }
    return when (part) {
        Part.CUSTOMIZATION, Part.SETTINGS -> {
            val table = if (part == Part.CUSTOMIZATION) CUSTOMIZATION_AREAS else SETTINGS_AREAS
            val found = table.filter { (_, area) -> names.any { it.substringBefore('@') in area } }.map { stringResource(it.first) }.toMutableList()
            val known = table.flatMap { it.second }.toSet()
            if (keys.any { it.startsWith("tdd_frames/") }) found += stringResource(R.string.settings_file_area_tdd)
            if (keys.any { !it.startsWith("tdd_frames/") && it.substringAfter('/').substringBefore('@') !in known }) found += stringResource(R.string.settings_file_area_other)
            names.mapNotNull { it.substringAfter("@sim", "").toIntOrNull() }.distinct().sorted().forEach { found += stringResource(R.string.settings_file_area_sim, it) }
            found.joinToString(", ")
        }
        Part.SCRIPTS -> {
            val list = file.names(part)
            listOfNotNull(
                pluralStringResource(R.plurals.settings_file_scripts, file.count(part), file.count(part)) + list.takeIf { it.isNotEmpty() }?.let { ": " + it.joinToString(", ") }.orEmpty(),
                if (ownScripts > 0) pluralStringResource(R.plurals.settings_file_replaces_scripts, ownScripts, ownScripts) else null,
            ).joinToString(" · ")
        }
        Part.FORCING -> pluralStringResource(R.plurals.settings_file_templates, file.count(part), file.count(part)) +
            file.names(part).takeIf { it.isNotEmpty() }?.let { ": " + it.joinToString(", ") }.orEmpty()
        Part.SPEEDTEST -> listOfNotNull(
            file.count(part).takeIf { it > 0 }?.let { pluralStringResource(R.plurals.settings_file_servers, it, it) },
            if (names.any { it != "servers" }) stringResource(R.string.settings_file_area_test_options) else null,
        ).joinToString(" · ").ifEmpty { stringResource(R.string.settings_file_part_speedtest_hint) }
    }
}

/** Customization sections by their keys. */
private val CUSTOMIZATION_AREAS: List<Pair<Int, Set<String>>> = listOf(
    R.string.customize_pages to setOf("modemNamesSide", "modemDensePages", "modemTitleVoice"),
    R.string.customize_ids to setOf("pciFormat", "nrCellIdFormat", "gnbLength", "tacFormat", "lteCellIdFormat", "wcdmaLacFormat", "wcdmaCellIdFormat", "gsmLacFormat", "gsmCellIdFormat"),
    R.string.customize_cells to setOf("modemCellsHead", "modemRowsNrNsa", "modemRowsNrSa", "modemRowsLte", "modemRowsOlder", "modemDenseRows", "modemServingShade", "modemSameCellBeams"),
    R.string.customize_ca to setOf("modemCaLayout", "modemSccInk"),
    R.string.customize_chart to setOf("modemChartLine", "modemChartFill", "modemChartSpan"),
    R.string.customize_lists to setOf("modemListOrder", "modemSignallingHints", "modemSignallingHeaders", "modemSignallingFollow", "modemMessagePane", "modemMessageBytes", "modemSignallingHidden", "modemSignallingTemplates"),
    R.string.customize_legend to setOf("modemLegends"),
    R.string.page_order_title to setOf("modemPageOrder"),
    R.string.settings_file_area_size to setOf("modemScale", "modemMessageZoom"),
)

/** Settings groups by their keys. */
private val SETTINGS_AREAS: List<Pair<Int, Set<String>>> = listOf(
    R.string.set_group_appearance to setOf("theme", "glass", "splashAnimation"),
    R.string.nav_modem_map to setOf(
        "mapStyle", "mapVariant", "mapSatelliteLabels", "modemOnMap", "modemMapHandovers", "modemMapSpeedDown", "modemMapSpeedUp",
        "modemMapValues", "modemMapMotion", "modemMapNsaLeg", "modemMapNrOnly", "modemMapMetric", "indoorPins", CellFiles.LOOKS,
    ),
    R.string.settings_file_area_reading to setOf("modemRate", "modemTaStep", "modemDiagMemoryDevice", "modemRawDiagLevel"),
    R.string.settings_file_area_location to setOf("modemGps", "gpsGuard"),
    R.string.set_group_battery to setOf("locationAlways", "keepScreenOn"),
    R.string.set_group_privacy to setOf("hiddenIds", "hiddenIdsInScreenshots", "modemShareAnonymous"),
    R.string.update_title to setOf("autoUpdate", "autoInstall"),
)

/** Shares a link as text and also copies it to the clipboard. */
private fun shareLink(context: Context, link: String, title: String) {
    context.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(title, link))
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
    context.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
