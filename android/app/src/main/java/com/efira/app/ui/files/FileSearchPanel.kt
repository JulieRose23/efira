package com.efira.app.ui.files

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.CellFileSearch
import com.efira.app.core.CellFiles
import com.efira.app.core.CellTech
import com.efira.app.core.FileCell
import com.efira.app.core.FileFound
import com.efira.app.core.FileSearchResult
import com.efira.app.modem.LatLon
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.easedListHeight
import com.efira.app.ui.components.easedRow
import com.efira.app.ui.components.pressable
import com.efira.app.ui.modem.TitleBarButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Cell file search state, held by the map rather than the panel, so the results survive while a result's site card
 * replaces the panel.
 */
@Stable
class FileSearchState internal constructor(open: Boolean, query: String) {
    var open by mutableStateOf(open)
        private set
    var query by mutableStateOf(query)
    internal var result by mutableStateOf<FileSearchResult?>(null)
    internal val list = LazyListState()

    /** The query [result] answers. */
    internal var answered: String? = null

    /** Set when opened via its button, so the field requests focus (not when returning from a card). */
    internal var focusWanted = false

    /** Opens with an empty query ([close] keeps the old one so the panel's exit animation still shows it). */
    fun show() {
        query = ""
        result = null
        answered = null
        list.requestScrollToItem(0)
        open = true
        focusWanted = true
    }

    fun close() {
        open = false
    }
}

@Composable
fun rememberFileSearch(): FileSearchState = rememberSaveable(
    saver = Saver(save = { listOf(it.open, it.query) }, restore = { FileSearchState(it[0] as Boolean, it[1] as String) }),
) { FileSearchState(open = false, query = "") }

@Composable
fun FileSearchButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    GlassBox(colors.glassControl, shape, modifier, shadow = 2.dp) {
        Box(Modifier.size(34.dp).pressable(onClick, shape = shape, pressedScale = 0.92f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_search, tint = colors.foreground, size = 16.dp, description = stringResource(R.string.files_search))
        }
    }
}

/**
 * Search over enabled cell files (CellFileSearch); results show the matching cells and the distance from [from], and
 * an empty query lists the nearest sites.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FileSearchPanel(
    search: FileSearchState,
    files: List<CellFiles.Entry>,
    techs: Int,
    /** Networks taken off the map. */
    hidden: Set<String>,
    from: () -> LatLon?,
    onSite: (FileFound) -> Unit,
    /** Maximum height. */
    room: Dp,
    modifier: Modifier = Modifier,
) {
    val colors = appColors
    val density = LocalDensity.current
    val query = search.query
    val place by rememberUpdatedState(from)
    LaunchedEffect(files, techs, hidden, query) {
        val changed = search.answered != query
        // Debounce typing.
        if (changed && search.answered != null) delay(TYPING_MS)
        val here = place()
        val result = withContext(Dispatchers.Default) { CellFileSearch.find(files, techs, query, here, hidden) { isActive } }
        search.result = result
        search.answered = query
        if (changed) search.list.requestScrollToItem(0)
    }
    // While typing, the panel takes its full height regardless of results so the field doesn't move; once the
    // keyboard hides it shrinks to fit.
    var opening by remember { mutableStateOf(search.focusWanted) }
    LaunchedEffect(Unit) {
        delay(OPENING_MS)
        opening = false
    }
    val typing = opening || WindowInsets.imeAnimationTarget.getBottom(density) > 0
    val filled = animateFloatAsState(if (typing) 1f else 0f, tween(HEIGHT_MS, easing = FastOutSlowInEasing), label = "search height")
    val height = Modifier.layout { measurable, constraints ->
        val max = room.roundToPx().coerceIn(0, constraints.maxHeight)
        val placeable = measurable.measure(constraints.copy(minHeight = (max * filled.value).roundToInt(), maxHeight = max))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(search) {
        if (search.focusWanted) {
            search.focusWanted = false
            focus.requestFocus()
        }
    }
    // Dragging the results hides the keyboard.
    val dragged by search.list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragged) { if (dragged) focusManager.clearFocus() }
    BackHandler { search.close() }
    val severalFiles = remember(files) { files.count { it.enabled && it.data != null } > 1 }
    GlassBox(colors.glassPanel, RoundedCornerShape(16.dp), modifier.then(height), shadow = 8.dp) {
        Column(Modifier.fillMaxWidth()) {
            val result = search.result
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                AppTextField(
                    query, { search.query = it.take(MAX_QUERY) }, stringResource(R.string.files_search_hint),
                    Modifier.weight(1f).focusRequester(focus),
                    icon = R.drawable.ic_search,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                    textStyle = AppType.sm,
                    trailing = {
                        androidx.compose.animation.AnimatedVisibility(query.isNotEmpty(), enter = fadeIn(tween(160)), exit = fadeOut(tween(120))) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (result != null) Text(
                                    result.total.toString(), style = AppType.xs.copy(fontFeatureSettings = "tnum"),
                                    color = if (result.total == 0) colors.destructive else colors.mutedForeground, modifier = Modifier.padding(start = 8.dp),
                                )
                                Box(Modifier.padding(start = 4.dp).size(32.dp).pressable({ search.query = "" }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                                    AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.modem_signalling_clear))
                                }
                            }
                        }
                    },
                )
                TitleBarButton(R.drawable.ic_close, stringResource(R.string.action_close), search::close)
            }
            result ?: return@Column
            LazyColumn(Modifier.weight(1f, fill = false).padding(bottom = 6.dp).easedListHeight(search.list), state = search.list) {
                items(result.found, key = { "${it.entry.id}/${it.index}" }) { found ->
                    Box(easedRow()) {
                        FoundRow(found, severalFiles) {
                            focusManager.clearFocus()
                            onSite(found)
                        }
                    }
                }
                val more = result.total - result.found.size
                if (more > 0 && query.isNotBlank()) item(key = "more") { Box(easedRow()) { Note(stringResource(R.string.files_search_more, more)) } }
                if (result.total == 0) item(key = "none") { Box(easedRow()) { Note(stringResource(R.string.files_search_none)) } }
            }
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = AppType.xs, color = appColors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp))
}

@Composable
private fun FoundRow(found: FileFound, withFile: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val site = found.site
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .pressable(onClick, shape = RoundedCornerShape(8.dp), pressedScale = 0.99f)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.height(20.dp), contentAlignment = Alignment.Center) {
            FileMark(site, size = 15.dp)
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(site.name, style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                found.distanceM?.let { Text((if (site.approximate) "~" else "") + distanceText(it), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1) }
            }
            for (line in foundLines(found)) {
                Text(line, style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            (site.address ?: site.description)?.let { Text(it, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (withFile) Text(found.entry.name, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Detail lines for a result: matched by name, the technologies and cell count; by node number, each node with its
 * cells; by cell, the first cells and how many more.
 */
@Composable
private fun foundLines(found: FileFound): List<String> {
    val cells = found.cells
    if (cells.isEmpty()) {
        val all = found.site.cells.size
        val techs = CellTech.of(found.site.techs).joinToString(" ") { it.generation }
        return listOf(techs + " · " + pluralStringResource(R.plurals.station_cells_count, all, all))
    }
    if (found.byNode) {
        val nodes = cells.groupBy { it.tech to it.node }.entries.toList()
        return nodes.take(MAX_LINES).mapIndexed { at, (node, list) ->
            val (tech, number) = node
            val more = if (at == MAX_LINES - 1 && nodes.size > MAX_LINES) " · +${nodes.size - MAX_LINES}" else ""
            "${nodeTitle(tech)} $number · " + pluralStringResource(R.plurals.station_cells_count, list.size, list.size) + more
        }
    }
    return cells.take(MAX_LINES).mapIndexed { at, cell ->
        cellLine(cell) + if (at == MAX_LINES - 1 && cells.size > MAX_LINES) " · +${cells.size - MAX_LINES}" else ""
    }
}

/** One-line cell summary: "B3 · 1500 · PCI 51 · 113931 / 32", plus its name if any. */
private fun cellLine(cell: FileCell): String = listOfNotNull(
    cell.band ?: cell.tech.title,
    cell.channel.takeIf { it >= 0 }?.toString(),
    cell.code.takeIf { it >= 0 }?.let { "${codeTitle(cell.tech)} $it" },
    cellText(cell).takeIf { cell.cell >= 0 },
    cell.name.takeIf { it.isNotEmpty() },
).joinToString(" · ")

private fun nodeTitle(tech: CellTech): String = when (tech) {
    CellTech.LTE -> "eNB"
    CellTech.NR -> "gNB"
    else -> "RNC"
}

@Composable
private fun distanceText(metres: Double): String = when {
    metres < 1_000 -> stringResource(R.string.modem_map_m, metres.toInt())
    else -> stringResource(R.string.modem_map_km, String.format(Locale.getDefault(), if (metres < 100_000) "%.1f" else "%.0f", metres / 1_000))
}

/** Max detail lines per result (cells or nodes). */
private const val MAX_LINES = 2

private const val MAX_QUERY = 80

/** How long to wait for the keyboard when opening; the panel's height animation after it hides. */
private const val OPENING_MS = 500L
private const val HEIGHT_MS = 260

/** Debounce delay after a keystroke. */
private const val TYPING_MS = 90L
