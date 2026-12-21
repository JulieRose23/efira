package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.longScreenshotTaken
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.qc.MbnConfig
import com.efira.app.modem.qc.MbnState
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.CardNote
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch

/**
 * Carrier configurations (MBN) loaded in the modem's PDC service (Qualcomm, root), with each SIM's current one and the
 * one pending for the next modem start. Switching deactivates the current one, then selects and activates the new
 * one; the modem applies it at once, losing service for a few seconds, and the list is re-read afterwards.
 */
@Composable
internal fun ColumnScope.MbnPart(modem: ModemMonitor, visible: Boolean, slot: Int?) {
    val colors = appColors
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var state by remember { mutableStateOf<MbnState?>(null) }
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }

    fun read() {
        if (reading) return
        reading = true
        error = null
        scope.launch {
            runCatching { modem.mbnRead() }.onSuccess { state = it }.onFailure { error = it.message ?: it.javaClass.simpleName }
            reading = false
        }
    }
    LaunchedEffect(visible) { if (visible && state == null) read() }

    val now = state
    // A modem holds a few hundred: sort once per reading. PDC selects by id, so one row per id.
    val sorted = remember(now) { now?.software.orEmpty().distinctBy { it.id }.sortedWith(compareBy({ it.name.orEmpty().lowercase() }, { it.where.orEmpty() })) }
    val words = remember(query) { query.split(' ', '\t').filter(String::isNotEmpty) }
    val found = remember(sorted, words) { if (words.isEmpty()) sorted else sorted.filter { config -> words.all { config.matches(it) } } }
    val list = rememberLazyListState()
    // Items before the pinned search: the note, the error and result lines, the configurations in use.
    val searchAt = 1 + (if (error != null) 1 else 0) + (if (done != null) 1 else 0) + 1
    // A narrower search from deep in the list starts its matches right under the pinned field.
    LaunchedEffect(words) { if (list.firstVisibleItemIndex > searchAt) list.scrollToItem(searchAt) }

    val captured = longScreenshotTaken()
    LazyColumn(Modifier.weight(1f, fill = false), state = list, contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        item(key = "note") { CardNote(stringResource(R.string.modem_mbn_note)) }
        error?.let { item(key = "error") { Problem(stringResource(R.string.modem_caps_read_failed, it)) } }
        done?.let { item(key = "done") { Text(it, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) } }
        if (now == null) {
            item(key = "reading") {
                Text(stringResource(if (reading) R.string.modem_caps_reading else R.string.modem_caps_no_answer), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(16.dp))
            }
            return@LazyColumn
        }
        item(key = "in-use") {
            Column(Modifier.fillMaxWidth()) {
                CapsHeading(stringResource(R.string.modem_mbn_in_use))
                for (sim in 0..1) {
                    val active = now.byId(now.active[sim])
                    val pending = now.byId(now.pending[sim])
                    CapsLine(stringResource(R.string.modem_sim, sim + 1), active?.name ?: now.active[sim]?.let { stringResource(R.string.modem_mbn_unknown) } ?: (now.defaultName ?: "—"))
                    if (pending != null && pending.id != active?.id) CapsLine("", stringResource(R.string.modem_mbn_pending, pending.name ?: pending.id))
                }
                now.platform?.let { platform -> CapsLine(stringResource(R.string.modem_mbn_platform), platform.where ?: platform.path ?: platform.id) }
                now.autoSelect[slot ?: 0]?.let { bits ->
                    val ways = listOfNotNull(
                        "ICCID".takeIf { bits and 0x01 != 0 },
                        stringResource(R.string.modem_mbn_auto_flex).takeIf { bits and 0x02 != 0 },
                        "IMSI".takeIf { bits and 0x04 != 0 },
                    )
                    CapsLine(
                        stringResource(R.string.modem_mbn_auto),
                        (if (ways.isEmpty()) stringResource(R.string.modem_mbn_auto_off) else stringResource(R.string.modem_mbn_auto_on, ways.joinToString(", "))) + "  (0x%02X)".format(bits),
                    )
                }
            }
        }
        // Pinned once scrolled to: the search stays at hand anywhere in the list. Filled, so rows pass under it.
        // Unpinned during a long screenshot so it does not repeat at every stitch seam.
        val search: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth().background(colors.background)) {
                CapsHeading(stringResource(R.string.modem_mbn_loaded, sorted.size))
                MbnSearch(query, { query = it }, found.size.takeIf { words.isNotEmpty() })
            }
        }
        if (captured) item(key = "search") { search() } else stickyHeader(key = "search") { search() }
        if (found.isEmpty() && sorted.isNotEmpty()) {
            item(key = "none") {
                Text(stringResource(R.string.modem_mbn_no_match), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp).animateItem(RowFade, RowMove, RowFade))
            }
        }
        items(found, key = { it.id }) { config ->
            Column(Modifier.fillMaxWidth().animateItem(RowFade, RowMove, RowFade)) {
                Hairline(colors.border.copy(alpha = colors.border.alpha * 0.5f))
                val users = (0..1).filter { now.active[it] == config.id }
                MbnRow(config, users, now.pending.filterValues { it == config.id }.keys, opened = open == config.id) {
                    open = if (open == config.id) null else config.id
                    confirm = null
                }
                AnimatedVisibility(open == config.id, enter = UNFOLD, exit = FOLD) {
                    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
                        config.path?.let { Text(it, style = AppType.xs, color = colors.mutedForeground) }
                        val facts = listOfNotNull(config.versionText?.let { stringResource(R.string.modem_mbn_version, it) }, config.size?.let { "%.1f KiB".format(it / 1024.0) })
                        if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 2.dp))
                        if (slot != null && slot !in users) {
                            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                                val sure = confirm == config.id
                                AppButton(
                                    stringResource(if (sure) R.string.modem_mbn_confirm else R.string.modem_mbn_use, slot + 1),
                                    {
                                        if (!sure) {
                                            confirm = config.id
                                        } else if (!busy) {
                                            busy = true
                                            done = null
                                            error = null
                                            scope.launch {
                                                val failure = modem.mbnSelect(slot, config.id, config.name)
                                                busy = false
                                                confirm = null
                                                if (failure != null) {
                                                    error = failure
                                                } else {
                                                    done = context.getString(R.string.modem_mbn_done, config.name ?: config.id)
                                                    // The modem reloads for a few seconds before the list is re-read.
                                                    kotlinx.coroutines.delay(RELOAD_MS)
                                                    open = null
                                                    read()
                                                }
                                            }
                                        }
                                    },
                                    kind = if (sure) ButtonKind.PRIMARY else ButtonKind.OUTLINE, height = 34.dp, enabled = !busy, loading = busy,
                                )
                            }
                            AnimatedVisibility(confirm == config.id, enter = UNFOLD, exit = FOLD) {
                                Text(stringResource(R.string.modem_mbn_warning), style = AppType.xs, color = colors.amber, modifier = Modifier.padding(top = 6.dp))
                            }
                        }
                    }
                }
            }
        }
        item(key = "reread") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.End) {
                AppButton(stringResource(R.string.modem_caps_reread), { read() }, kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !reading && !busy)
            }
        }
    }
}

/**
 * A word of the search in the name or the carrier part of the path, case aside: "a1 austria", "eu volte". Not the id:
 * short words would match its hex digits.
 */
private fun MbnConfig.matches(word: String): Boolean =
    name?.contains(word, ignoreCase = true) == true || (where ?: path)?.contains(word, ignoreCase = true) == true

/** The search field; [found] is the match count while a query is typed. */
@Composable
private fun MbnSearch(query: String, onQuery: (String) -> Unit, found: Int?) {
    val colors = appColors
    val focus = LocalFocusManager.current
    AppTextField(
        query, onQuery, stringResource(R.string.modem_mbn_search_hint),
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp),
        icon = R.drawable.ic_search,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        textStyle = AppType.sm,
        trailing = if (found == null) null else {
            {
                Text(
                    found.toString(), style = AppType.xs.copy(fontFeatureSettings = "tnum"),
                    color = if (found == 0) colors.destructive else colors.mutedForeground, modifier = Modifier.padding(start = 8.dp),
                )
                Box(Modifier.padding(start = 4.dp).size(32.dp).pressable({ onQuery("") }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.modem_signalling_clear))
                }
            }
        },
    )
}

/** Rows coming and going with the search: 200 ms with the app's ease-out curve. */
private val RowFade = androidx.compose.animation.core.tween<Float>(200, easing = androidx.compose.animation.core.CubicBezierEasing(0f, 0f, 0.2f, 1f))
private val RowMove = androidx.compose.animation.core.tween<androidx.compose.ui.unit.IntOffset>(200, easing = androidx.compose.animation.core.CubicBezierEasing(0f, 0f, 0.2f, 1f))

private const val FOLD_MS = 240
private val UNFOLD = androidx.compose.animation.expandVertically(androidx.compose.animation.core.tween(FOLD_MS), expandFrom = Alignment.Top) +
    androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(FOLD_MS))
private val FOLD = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(FOLD_MS), shrinkTowards = Alignment.Top) +
    androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(FOLD_MS))

/** Time the modem needs to load a new configuration before the list is re-read. */
private const val RELOAD_MS = 8_000L

@Composable
private fun MbnRow(config: MbnConfig, users: List<Int>, pending: Set<Int>, opened: Boolean, onClick: () -> Unit) {
    val colors = appColors
    Column(Modifier.fillMaxWidth().pressable(onClick, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(config.name ?: config.id.take(12), style = AppType.smMedium, color = if (users.isNotEmpty()) colors.primary else colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            val marks = users.map { "SIM ${it + 1}" } + pending.map { "SIM ${it + 1} ⟳" }
            if (marks.isNotEmpty()) Text(marks.joinToString("  "), style = AppType.xs, color = colors.primary)
        }
        // The short location hides while the details show the full path.
        config.where?.let { where ->
            AnimatedVisibility(!opened, enter = UNFOLD, exit = FOLD) {
                Text(where, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
