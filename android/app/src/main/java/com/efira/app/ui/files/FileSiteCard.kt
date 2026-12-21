package com.efira.app.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.CellFiles
import com.efira.app.core.CellTech
import com.efira.app.core.FileCell
import com.efira.app.core.FileSite
import com.efira.app.core.SiteLook
import com.efira.app.core.SiteNetwork
import com.efira.app.modem.CollectedOnSite
import com.efira.app.map.SiteLabels
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import java.util.Locale

/** An opened file site: the file, the site's index in it, the site, and the cells a search [found] (to highlight). */
class OpenFileSite(val entry: CellFiles.Entry, val index: Int, val site: FileSite, found: List<FileCell> = emptyList()) {
    /** The sites on its mast, which the map has as one mark: the card shows them together. */
    val mast: List<FileSite> = site.onMast

    /** Empty when the search found all of the card's cells. */
    val marked: Set<FileCell> = if (found.size < mast.sumOf { it.cells.size }) found.toSet() else emptySet()
}

/** A cell of the card: the file's, or the [collected] one in its place or beside it. */
private class CardCell(val cell: FileCell, val collected: CollectedOnSite?)

/** [collected]: what the phone has found of the mast's cells. [onPlace] puts the site in its place by hand, null for a file's. */
@Composable
fun FileSiteCard(open: OpenFileSite, collected: List<CollectedOnSite>, onLook: (SiteNetwork, SiteLook?) -> Unit, onPlace: (() -> Unit)?, onClose: () -> Unit) {
    val colors = appColors
    val mast = open.mast
    val first = mast.first()
    val density = LocalDensity.current
    var choosing by remember { mutableStateOf(false) }
    // Scroll to the first highlighted cell if the card overflows.
    val cellsOf = remember(open, collected) {
        mast.associateWith { site ->
            val here = collected.filter { it.site == site }
            val own = site.cells.map { cell -> here.firstOrNull { it.was == cell || it.now == cell }.let { CardCell(it?.now ?: cell, it) } }
            (own + here.filter { it.was == null && it.now !in site.cells }.map { CardCell(it.now, it) }).sortedWith(compareBy({ it.cell.tech }, { it.cell.node }, { it.cell.cell }))
        }
    }
    val firstMarked = mast.firstNotNullOfOrNull { site -> cellsOf.getValue(site).firstOrNull { it.cell in open.marked } }?.cell
    val intoView = remember(open) { BringIntoViewRequester() }
    LaunchedEffect(open) {
        if (firstMarked == null) return@LaunchedEffect
        delay(MARKED_SETTLE_MS)
        val margin = with(density) { MARKED_MARGIN.toPx() }
        intoView.bringIntoView(Rect(0f, -margin, 1f, margin))
    }
    Column(Modifier.fillMaxWidth()) {
        // The header stays fixed above the scrolling cells.
        Row(Modifier.padding(start = 10.dp, end = 8.dp, top = 14.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(36.dp).pressable({ choosing = !choosing }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                TurningMark(lookOf(first.network), size = 24.dp, hollow = first.hollow, pale = first.pale)
            }
            Column(Modifier.weight(1f)) {
                Text(mastName(mast), style = AppType.lg, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(first.network.title, open.entry.name).joinToString(" · "), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Box(Modifier.size(36.dp).pressable(onClose, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 18.dp, description = stringResource(R.string.file_site_close))
            }
        }
        Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            LookPicker(first.network.takeIf { choosing }, onLook, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp))
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (tech in CellTech.entries) {
                    val cells = mast.sumOf { site -> cellsOf.getValue(site).count { it.cell.tech == tech } }
                    if (cells == 0) continue
                    Box(Modifier.height(24.dp).background(colors.muted, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                        Text("${tech.generation} · $cells", style = AppType.xsSemibold, color = colors.foreground)
                    }
                }
            }
            Column(Modifier.padding(top = 10.dp)) {
                mast.firstNotNullOfOrNull { it.address }?.let { CopyRow(R.drawable.ic_building, it, stringResource(R.string.file_site_copy_address)) }
                mast.mapNotNull { it.description }.distinct().joinToString("\n").ifEmpty { null }?.let {
                    CopyRow(R.drawable.ic_note, it, stringResource(R.string.file_site_copy_description), lines = DESCRIPTION_LINES)
                }
                CopyRow(R.drawable.ic_location, String.format(Locale.ROOT, "%.5f, %.5f", first.lat, first.lon), stringResource(R.string.file_site_copy))
                if (onPlace != null || first.approximate) PlaceRow(first.accuracyM.takeIf { first.approximate }, onPlace)
            }
            for (tech in CellTech.entries) for (site in mast) {
                val cells = cellsOf.getValue(site).filter { it.cell.tech == tech }
                if (cells.isEmpty()) continue
                Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${tech.title} · ${cells.size}", style = AppType.smSemibold, color = colors.foreground)
                    if (mast.size > 1) Text(site.name, style = AppType.sm, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
                }
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    CellRow(listOf(stringResource(R.string.file_site_cell), codeTitle(tech), stringResource(R.string.file_site_channel), stringResource(R.string.file_site_azimuth), areaTitle(tech)), head = true)
                    for (each in cells) {
                        val cell = each.cell
                        val marked = cell in open.marked
                        val here = if (marked && cell == firstMarked) Modifier.bringIntoViewRequester(intoView) else Modifier
                        CellRow(
                            listOf(cellText(cell), cell.code.shown(), channelText(cell), if (cell.azimuth >= 0) "${cell.azimuth}°" else "—", cell.area.shown()),
                            modifier = here, marked = marked,
                        )
                        each.collected?.let { found ->
                            val day = dayText(found.cell.last)
                            val was = changes(found).joinToString(" · ") { (name, was) -> "$name $was" }
                            Text(
                                if (was.isEmpty()) stringResource(R.string.file_site_collected, day) else stringResource(R.string.file_site_collected_was, day, was),
                                style = AppType.xs, color = colors.brandBlue, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (cell.name.isNotEmpty() && cell.name != site.name) Text(cell.name, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Text(stringResource(if (onPlace != null) R.string.file_site_note_collected else R.string.file_site_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp))
        }
    }
}

/** The names of a mast's sites, the operator's only once: «Vodafone 13321 · NR 5516». */
private fun mastName(mast: List<FileSite>): String {
    val names = mast.map { it.name }.distinct()
    return (names.take(1) + names.drop(1).map { SiteLabels.plain(it, mast.first().network.title) }).joinToString(" · ")
}

/** The site's address, description or coordinates, with a button that copies them. */
@Composable
private fun CopyRow(icon: Int, text: String, description: String, lines: Int = 3) {
    val colors = appColors
    val clipboard = LocalClipboardManager.current
    Row(
        Modifier.padding(start = 16.dp, end = 8.dp).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AppIcon(icon, tint = colors.mutedForeground, size = 14.dp)
        Text(text, style = AppType.sm.copy(fontFeatureSettings = "tnum"), color = colors.foreground, maxLines = lines, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Box(Modifier.size(32.dp).pressable({ clipboard.setText(AnnotatedString(text)) }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_copy, tint = colors.mutedForeground, size = 15.dp, description = description)
        }
    }
}

/** How exact the place is, by [accuracyM], and the way to set it by hand. */
@Composable
private fun PlaceRow(accuracyM: Int?, onPlace: (() -> Unit)?) {
    Row(
        Modifier.padding(start = 36.dp, end = 16.dp).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            if (accuracyM != null) stringResource(R.string.file_site_accuracy, accuracyM) else "", style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = appColors.mutedForeground,
            modifier = Modifier.weight(1f),
        )
        if (onPlace != null) SetButton(stringResource(R.string.file_site_place), onPlace, size = BtnSize.SM, icon = R.drawable.ic_edit)
    }
}

@Composable
private fun CellRow(values: List<String>, modifier: Modifier = Modifier, head: Boolean = false, marked: Boolean = false) {
    val colors = appColors
    val weights = listOf(1.7f, 0.8f, 1.4f, 0.8f, 1f)
    // The highlight extends beyond the row on all sides so the columns don't shift.
    val plate = colors.primary.copy(alpha = 0.18f)
    Row(
        modifier.fillMaxWidth().then(
            if (!marked) Modifier else Modifier.drawBehind {
                val x = 6.dp.toPx()
                val y = 2.5.dp.toPx()
                drawRoundRect(plate, Offset(-x, -y), Size(size.width + 2 * x, size.height + 2 * y), CornerRadius(6.dp.toPx()))
            },
        ),
    ) {
        values.forEachIndexed { index, value ->
            Text(
                value,
                style = (if (head) AppType.xsMedium else AppType.xs).copy(fontFeatureSettings = "tnum"),
                color = if (head) colors.mutedForeground else colors.foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = if (index == 0) TextAlign.Start else TextAlign.End,
                modifier = Modifier.weight(weights[index]),
            )
        }
    }
}

private fun Int.shown(): String = if (this >= 0) toString() else "—"

/** A cell as its technology names it: CI; RNC / C-Id; eNB / cell; gNB / cell. */
internal fun cellText(cell: FileCell): String = when {
    cell.cell < 0 -> "—"
    cell.tech == CellTech.GSM || cell.node < 0 -> cell.cell.toString()
    else -> "${cell.node} / ${cell.cell}"
}

private fun channelText(cell: FileCell): String = listOfNotNull(cell.channel.takeIf { it >= 0 }?.toString(), cell.band).joinToString(" · ").ifEmpty { "—" }

internal fun codeTitle(tech: CellTech): String = when (tech) {
    CellTech.GSM -> "BSIC"
    CellTech.UMTS -> "PSC"
    else -> "PCI"
}

@Composable
private fun areaTitle(tech: CellTech): String = if (tech == CellTech.GSM || tech == CellTech.UMTS) "LAC" else "TAC"

/** Delay before scrolling to a highlighted cell, so the card has settled. */
private const val MARKED_SETTLE_MS = 260L

/** Margin kept from the card's edges when scrolling to a cell. */
private val MARKED_MARGIN = 120.dp

/** Lines of a site's description in the card. */
private const val DESCRIPTION_LINES = 6
