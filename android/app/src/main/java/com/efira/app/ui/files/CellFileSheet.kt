package com.efira.app.ui.files

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.CellField
import com.efira.app.core.CellFileData
import com.efira.app.core.CellFileFormat
import com.efira.app.core.CellFiles
import com.efira.app.core.CellTech
import com.efira.app.core.NetworkLooks
import com.efira.app.core.NetworkShare
import com.efira.app.core.Operator
import com.efira.app.core.SiteLook
import com.efira.app.core.SiteNetwork
import com.efira.app.core.SkipReason
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.modem.ChoicePill
import com.efira.app.ui.modem.FitText
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SettingsGroup
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.text.NumberFormat

/** Cell file sheet state: reading, failed, parsed but not yet added, or added. */
sealed interface FileSheet {
    class Reading : FileSheet {
        /** How much of the file is read, 0–1; written by the reading thread. */
        var share by mutableFloatStateOf(0f)
    }
    class Failed(val message: String) : FileSheet
    class New(val pending: CellFiles.Pending) : FileSheet
    class Kept(val entry: CellFiles.Entry) : FileSheet
}

/** What the sheet shows; a change within one is in place. */
private enum class SheetPart { READING, FAILED, FILE }

private val FileSheet.part: SheetPart
    get() = when (this) {
        is FileSheet.Reading -> SheetPart.READING
        is FileSheet.Failed -> SheetPart.FAILED
        is FileSheet.New -> SheetPart.FILE
        is FileSheet.Kept -> if (entry.data != null) SheetPart.FILE else if (entry.failed) SheetPart.FAILED else SheetPart.READING
    }

@Composable
fun CellFileSheet(
    sheet: FileSheet?,
    onDismiss: () -> Unit,
    onNetwork: (Operator?) -> Unit,
    onAdd: () -> Unit,
    onShow: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onLook: (SiteNetwork, SiteLook?) -> Unit,
) {
    // Keep the last content while the sheet animates out.
    var shown by remember { mutableStateOf<FileSheet?>(null) }
    if (sheet != null) shown = sheet
    GlassModalSheet(sheet != null, onDismiss) {
        val now = shown ?: return@GlassModalSheet
        AnimatedContent(
            now, contentKey = { it.part }, contentAlignment = Alignment.TopCenter,
            transitionSpec = { fadeIn(tween(200, delayMillis = 60)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = true) { _, _ -> tween(260, easing = FastOutSlowInEasing) } },
            label = "cell file",
        ) { content ->
            Column(Modifier.fillMaxWidth()) {
                val data = (content as? FileSheet.New)?.pending?.data ?: (content as? FileSheet.Kept)?.entry?.data
                when {
                    content is FileSheet.New -> FileBody(content.pending.name, content.pending.bytes, content.pending.data, content.pending.network, onNetwork, onLook) {
                        val ok = content.pending.data.missing.isEmpty() && content.pending.data.sites.isNotEmpty()
                        SetButton(stringResource(R.string.file_add), onAdd, Modifier.weight(1f), kind = BtnKind.PRIMARY, enabled = ok)
                        SetButton(stringResource(R.string.file_cancel), onDismiss, Modifier.weight(1f))
                    }
                    content is FileSheet.Kept && data != null -> FileBody(content.entry.name, content.entry.bytes, data, content.entry.network, onNetwork = null, onLook) {
                        SetButton(stringResource(R.string.file_show), onShow, Modifier.weight(1f), kind = BtnKind.PRIMARY, enabled = data.sites.isNotEmpty())
                        SetButton(null, onSave, icon = R.drawable.ic_download, description = stringResource(R.string.file_save_copy))
                        SetButton(stringResource(R.string.file_delete), onDelete, Modifier.weight(1f), kind = BtnKind.DESTRUCTIVE_GHOST)
                    }
                    content.part == SheetPart.READING -> ReadingPart { (content as? FileSheet.Reading)?.share }
                    else -> Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(stringResource(R.string.file_unreadable), style = AppType.lg, color = appColors.foreground)
                        val message = (content as? FileSheet.Failed)?.message ?: (content as? FileSheet.Kept)?.entry?.name
                        if (!message.isNullOrEmpty()) Text(message, style = AppType.sm, color = appColors.mutedForeground)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SetButton(stringResource(R.string.file_cancel), onDismiss, Modifier.weight(1f))
                            if (content is FileSheet.Kept) SetButton(stringResource(R.string.file_delete), onDelete, Modifier.weight(1f), kind = BtnKind.DESTRUCTIVE_GHOST)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadingPart(share: () -> Float?) = ProgressPart(stringResource(R.string.file_reading), Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 26.dp), share)

/** How far a file is read or written; [share] is null where it is not known. */
@Composable
internal fun ProgressPart(text: String, modifier: Modifier = Modifier, share: () -> Float?) {
    val colors = appColors
    val read = share()
    val drawn by animateFloatAsState(read ?: 0f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow), label = "file read")
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.width(16.dp).height(16.dp), color = colors.foreground, strokeWidth = 1.5.dp)
            Text(text, style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.weight(1f))
            if (read != null) Text("${(drawn * 100).toInt()}%", style = AppType.sm.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground)
        }
        if (read != null) Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(colors.border)) {
            Box(Modifier.fillMaxWidth(drawn.coerceIn(0.02f, 1f)).height(4.dp).background(colors.primary))
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.FileBody(
    name: String,
    bytes: Long,
    data: CellFileData,
    network: Operator?,
    /** Null for an added file: its network was chosen when it was added. */
    onNetwork: ((Operator?) -> Unit)?,
    onLook: (SiteNetwork, SiteLook?) -> Unit,
    buttons: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val colors = appColors
    val count = remember { NumberFormat.getIntegerInstance() }
    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(top = 6.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppIcon(R.drawable.ic_file_attachment, tint = colors.foreground, size = 18.dp)
            Text(name, style = AppType.lg, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        val kind = if (data.format == CellFileFormat.CLF) "CLF" else "CSV «${if (data.separator == '\t') "Tab" else data.separator.toString()}»"
        Text(
            "$kind · ${stringResource(R.string.file_rows, count.format(data.rows))} · ${size(bytes)}",
            style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(top = 2.dp, bottom = 14.dp),
        )
        if (data.missing.isNotEmpty()) {
            val names = data.missing.map { fieldName(it) }
            Notice(stringResource(R.string.file_missing, names.joinToString(", ")))
            Spacer(Modifier.height(14.dp))
        }
        val skipped = data.skipped.values.sum()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Kpi(stringResource(R.string.file_kpi_sites), count.format(data.sites.size), Modifier.weight(1f))
            Kpi(stringResource(R.string.file_kpi_cells), count.format(data.cellCount), Modifier.weight(1f))
            Kpi(stringResource(R.string.file_kpi_legacy), count.format(data.legacySites), Modifier.weight(1f))
            Kpi(stringResource(R.string.file_kpi_skipped), count.format(skipped), Modifier.weight(1f), warn = skipped > 0)
        }
        Spacer(Modifier.height(20.dp))
        SettingsGroup(stringResource(R.string.file_techs)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (tech in CellTech.entries) {
                    val cells = data.cellsOf(tech)
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(tech.generation, style = AppType.xsSemibold, color = if (cells > 0) colors.foreground else colors.mutedForeground)
                        Text(count.format(cells), style = AppType.sm.copy(fontFeatureSettings = "tnum"), color = if (cells > 0) colors.foreground else colors.mutedForeground)
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        if (data.noNetwork && onNetwork != null) {
            // The file has no network column: the operator comes from the picker.
            SettingsGroup(stringResource(R.string.file_network)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (operator in Operator.entries) ChoicePill(network == operator, operator.title, { onNetwork(operator) }, Modifier.weight(1f))
                    ChoicePill(network == null, stringResource(R.string.file_network_other), { onNetwork(null) }, Modifier.weight(1f))
                }
            }
        } else {
            val chosen by NetworkLooks.chosen.collectAsStateWithLifecycle()
            val networks = remember(data, chosen) { NetworkShare.merge(data.networks) }
            // The network whose look is being chosen, by its key.
            var open by remember(data) { mutableStateOf<String?>(null) }
            SettingsGroup(stringResource(R.string.file_networks)) {
                for (share in networks.take(NETWORKS)) key(share.network) {
                    val key = share.network.key
                    NetworkRow(share.network, count.format(share.sites), open == key, { open = key.takeIf { it != open } }, onLook)
                }
                val more = networks.size - NETWORKS
                if (more > 0) SettingsRow(stringResource(R.string.file_networks_more, more))
            }
        }
        if (data.columns.isNotEmpty()) {
            Spacer(Modifier.height(20.dp))
            SettingsGroup(stringResource(R.string.file_columns)) {
                for (column in data.columns) ColumnRow(fieldName(column.field), column.header, column.sample)
            }
        }
        if (skipped > 0) {
            Spacer(Modifier.height(20.dp))
            SettingsGroup(stringResource(R.string.file_kpi_skipped)) {
                for ((reason, rows) in data.skipped) {
                    SettingsRow(stringResource(if (reason == SkipReason.NO_PLACE) R.string.file_skip_place else R.string.file_skip_tech)) {
                        Text(count.format(rows), style = AppType.smMedium.copy(fontFeatureSettings = "tnum"), color = Color(0xFFFBBF24))
                    }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), content = buttons)
}

/** A network with its mark and number of sites; [open], the choice of its look is under it. */
@Composable
private fun NetworkRow(network: SiteNetwork, sites: String, open: Boolean, onOpen: () -> Unit, onLook: (SiteNetwork, SiteLook?) -> Unit) {
    val colors = appColors
    val turn by animateFloatAsState(if (open) 180f else 0f, tween(200), label = "network row")
    Column {
        SettingsRow(network.title ?: stringResource(R.string.file_network_other), onClick = onOpen) {
            TurningMark(lookOf(network), size = 16.dp)
            Text(sites, style = AppType.smMedium.copy(fontFeatureSettings = "tnum"), color = colors.foreground)
            AppIcon(R.drawable.ic_arrow_down, Modifier.rotate(turn), tint = colors.mutedForeground, size = 14.dp)
        }
        LookPicker(network.takeIf { open }, onLook, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
    }
}

@Composable
private fun Kpi(title: String, value: String, modifier: Modifier = Modifier, warn: Boolean = false) {
    val colors = appColors
    Column(
        modifier.background(colors.muted.copy(alpha = if (colors.isDark) 0.45f else 0.6f), RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        // «1,026,495» is wider than its quarter of the row.
        FitText(value, AppType.lg.copy(fontFeatureSettings = "tnum"), if (warn) Color(0xFFFBBF24) else colors.foreground, Modifier.fillMaxWidth(), TextAlign.Start)
    }
}

@Composable
private fun Notice(text: String) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().background(Color(0x26EF4444), RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(R.drawable.ic_alert_circle, tint = Color(0xFFEF4444), size = 16.dp)
        Text(text, style = AppType.sm, color = colors.foreground)
    }
}

/** A detected column: its mapped field, header and first value. */
@Composable
private fun ColumnRow(field: String, header: String, sample: String) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(field, style = AppType.smMedium, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(110.dp))
        Box(Modifier.weight(1f)) { Text(header, style = AppType.sm, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Text(sample, style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.width(96.dp))
    }
}

@Composable
private fun fieldName(field: CellField): String = stringResource(
    when (field) {
        CellField.TECH -> R.string.file_field_tech
        CellField.MCC -> R.string.file_field_mcc
        CellField.MNC -> R.string.file_field_mnc
        CellField.PLMN -> R.string.file_field_plmn
        CellField.OPERATOR -> R.string.file_field_operator
        CellField.SITE -> R.string.file_field_site
        CellField.LAT -> R.string.file_field_lat
        CellField.LON -> R.string.file_field_lon
        CellField.AREA -> R.string.file_field_area
        CellField.NODE -> R.string.file_field_node
        CellField.CELL -> R.string.file_field_cell
        CellField.CID -> R.string.file_field_cid
        CellField.CODE -> R.string.file_field_code
        CellField.CHANNEL -> R.string.file_field_channel
        CellField.BAND -> R.string.file_field_band
        CellField.AZIMUTH -> R.string.file_field_azimuth
        CellField.NAME -> R.string.file_field_name
        CellField.GNB_BITS -> R.string.file_field_gnb_bits
        CellField.ACCURACY -> R.string.file_field_accuracy
        CellField.ADDRESS -> R.string.file_field_address
        CellField.DESCRIPTION -> R.string.file_field_description
    },
)

/** Networks listed; a file of the whole world has hundreds. */
private const val NETWORKS = 24

private fun size(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
}
