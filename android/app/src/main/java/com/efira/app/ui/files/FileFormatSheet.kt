package com.efira.app.ui.files

import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.CellFiles
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SettingsGroup
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/** A cell-file column: name (or aliases), whether it is required, and its description string. */
private class FormatColumn(val name: String, val needed: Boolean, val text: Int)

/** The columns from docs/cell-file.md. */
private val COLUMNS = listOf(
    FormatColumn("tech", true, R.string.files_format_col_tech),
    FormatColumn("mcc, mnc", true, R.string.files_format_col_network),
    FormatColumn("lat, lon", true, R.string.files_format_col_place),
    FormatColumn("site", false, R.string.files_format_col_site),
    FormatColumn("operator", false, R.string.files_format_col_operator),
    FormatColumn("address", false, R.string.files_format_col_address),
    FormatColumn("description", false, R.string.files_format_col_description),
    FormatColumn("area", false, R.string.files_format_col_area),
    FormatColumn("node", false, R.string.files_format_col_node),
    FormatColumn("cell", false, R.string.files_format_col_cell),
    FormatColumn("cid", false, R.string.files_format_col_cid),
    FormatColumn("code", false, R.string.files_format_col_code),
    FormatColumn("channel", false, R.string.files_format_col_channel),
    FormatColumn("band", false, R.string.files_format_col_band),
    FormatColumn("azimuth", false, R.string.files_format_col_azimuth),
    FormatColumn("name", false, R.string.files_format_col_name),
    FormatColumn("gnb_bits", false, R.string.files_format_col_gnb_bits),
    FormatColumn("accuracy", false, R.string.files_format_col_accuracy),
)

/** The template's rows without comments. */
private val EXAMPLE = CellFiles.TEMPLATE.lines().filter { it.isNotBlank() && !it.startsWith("#") }.joinToString("\n")

/** Cell file format reference (docs/cell-file.md). */
@Composable
fun FileFormatSheet(visible: Boolean, onDismiss: () -> Unit, onTemplate: () -> Unit) {
    GlassModalSheet(visible, onDismiss, tall = true) {
        val colors = appColors
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(top = 6.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppIcon(R.drawable.ic_file_attachment, tint = colors.foreground, size = 18.dp)
                Text(stringResource(R.string.files_format), style = AppType.lg, color = colors.foreground)
            }
            Text(stringResource(R.string.files_format_intro), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(top = 2.dp, bottom = 14.dp))
            SettingsGroup(stringResource(R.string.files_format_rules)) {
                for (rule in listOf(R.string.files_format_rule_rows, R.string.files_format_rule_separator, R.string.files_format_rule_comment, R.string.files_format_rule_site)) {
                    Text(stringResource(rule), style = AppType.sm, color = colors.foreground, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp))
                }
            }
            Spacer(Modifier.height(20.dp))
            SettingsGroup(stringResource(R.string.files_format_columns)) {
                for (column in COLUMNS) ColumnHelp(column)
            }
            Note(stringResource(R.string.files_format_looks))
            Note(stringResource(R.string.files_format_modem))
            Note(stringResource(R.string.files_format_aliases))
            Spacer(Modifier.height(20.dp))
            SettingsGroup(stringResource(R.string.files_format_example)) {
                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(EXAMPLE, style = AppType.monoSm, color = colors.foreground, softWrap = false)
                }
            }
            Note(stringResource(R.string.files_format_clf))
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SetButton(stringResource(R.string.files_template_save), onTemplate, Modifier.weight(1f), kind = BtnKind.PRIMARY)
            SetButton(stringResource(R.string.file_site_close), onDismiss, Modifier.weight(1f))
        }
    }
}

@Composable
private fun ColumnHelp(column: FormatColumn) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.width(84.dp)) {
            Text(column.name, style = AppType.monoSm, color = colors.foreground)
            if (column.needed) Text(stringResource(R.string.files_format_needed), style = AppType.px10, color = colors.primary)
        }
        Text(stringResource(column.text), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
}
