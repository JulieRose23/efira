package com.efira.app.ui.modem

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.input.ImeAction
import com.efira.app.core.MessagePane
import com.efira.app.core.Stored
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import com.efira.app.ui.settings.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.efira.app.R
import com.efira.app.modem.FileMatch
import com.efira.app.modem.ModemEvent
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.CapabilityCombos
import com.efira.app.modem.asn1.CapabilityExchange
import com.efira.app.modem.asn1.MessageCarriers
import com.efira.app.modem.asn1.NamedCarrier
import com.efira.app.modem.qc.CaComboSet
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.log.LogStore
import com.efira.app.modem.log.ModemSession
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import com.efira.app.modem.qc.L3Filter
import com.efira.app.modem.qc.L3FilterTemplate
import com.efira.app.modem.qc.L3Kind
import com.efira.app.modem.qc.L3Kinds
import com.efira.app.modem.qc.Tick
import com.efira.app.ui.filters.TickBox
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.longScreenshotTaken
import com.efira.app.ui.components.pressTint
import com.efira.app.ui.components.pressable
import com.efira.app.ui.components.screenChange
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.settings.hideId
import com.efira.app.ui.settings.hideIdsIn
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** List page padding; the bottom clears the floating bar (and the replay bar while the page is held). */
internal val ListPagePadding = PaddingValues(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 150.dp)

/** Row divider alpha factor; a little fainter than in other lists. */
private const val ROW_LINE = 0.8f

private fun clock(at: Long): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(at))

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SignallingPage(
    /** The session's messages up to the page's moment. */
    momentMessages: List<L3Message>,
    decode: (L3Message) -> AsnNode?,
    onMoment: (Long) -> Unit,
    zoom: Stored<Float>,
    /** Whether the bytes under a message's fields are unfolded, for every message. */
    bytes: Stored<Boolean>,
    hiddenKinds: Stored<Set<String>>,
    templates: Stored<List<L3FilterTemplate>>,
    padding: PaddingValues = ListPagePadding,
    newestLast: Boolean = false,
    /** Show MessageFacts hints; the search then matches them too. */
    hints: Boolean = false,
    /** Prefix the decoded fields with the log's own header (MessageHeaders). */
    headers: Boolean = false,
    /** Closing a message moves the page to its moment ([onMoment]); for logs and held moments. */
    follow: Boolean = false,
    firstPane: MessagePane = MessagePane.OVERVIEW,
    /** Where a message too long for the clipboard is saved as a text file (beside the saved logs). */
    logs: LogStore,
    /** The phone and network of a UE Capability Information, for sharing its combinations; blocking. */
    originOf: (L3Message) -> CapabilityOrigin? = { null },
    /**
     * The SIM's whole list, later messages too, where a UE Capability Information looks for the rest of its exchange
     * (CapabilityExchange); null: the page's own list.
     */
    wholeList: () -> List<L3Message>? = { null },
    /** A UE Capability Information's containers as sent (MessageDecoder.capabilityContainers), for sharing; blocking. */
    containersOf: (L3Message) -> List<Pair<String, ByteArray>> = { emptyList() },
    /** Takes the list's scroll state (true) and gives it back (false), for the arrow to the newest (NewestArrow). */
    arrow: (ListAt, Boolean) -> Unit = { _, _ -> },
    /** Stations of the cells the messages name; null without cell files. */
    stations: MessageStations? = null,
) {
    val colors = appColors
    val scope = rememberCoroutineScope()
    var opened by remember { mutableStateOf<OpenMessage?>(null) }
    // Marked by identity, not index, so another session's list marks nothing.
    var marked by remember { mutableStateOf<L3Message?>(null) }
    // Asks to scroll the marked row into view after a jump.
    var reveal by remember { mutableStateOf(false) }
    // After a jump to a message's moment, the list keeps later messages and its scroll position (see KeptList).
    var kept by remember { mutableStateOf<KeptList<L3Message>?>(null) }
    val keep = kept?.takeIf { it.holds(momentMessages) }
    if (kept != null && keep == null) SideEffect { kept = null }
    // Frozen while a long screenshot scrolls so arriving messages do not shift rows between captured frames.
    val captured = longScreenshotTaken()
    val frozen = remember { arrayOfNulls<List<L3Message>>(1) }
    val liveMessages = keep?.list ?: momentMessages
    if (!captured) frozen[0] = null else if (frozen[0] == null) frozen[0] = liveMessages
    val messages = frozen[0] ?: liveMessages
    val firstTab = if (firstPane == MessagePane.FIELDS) MessageTab.FIELDS else MessageTab.OVERVIEW
    var tab by remember { mutableStateOf(firstTab) }
    val stepping = remember { Stepping() }
    var listSearching by rememberSaveable { mutableStateOf(false) }
    var listQuery by rememberSaveable { mutableStateOf("") }
    var listFocusAsked by remember { mutableStateOf(false) }
    var filtering by remember { mutableStateOf(false) }
    val hidden by hiddenKinds.state.collectAsState()
    val filter = remember(hidden) { L3Filter(hidden) }
    // The query applies only while the field is open; closing it keeps the text.
    val words = remember(listQuery, listSearching) { if (listSearching) L3Kinds.words(listQuery) else emptyList() }
    val context = LocalContext.current
    // Looked up for the whole list off the main thread when the search opens; new messages' then one by one.
    var stationsReady by remember(stations) { mutableStateOf(false) }
    LaunchedEffect(stations, listSearching) {
        if (stations == null || !listSearching || stationsReady) return@LaunchedEffect
        withContext(Dispatchers.Default) {
            for (message in messages) {
                ensureActive()
                stations.wordsOf(message)
            }
        }
        stationsReady = true
    }
    val picker = remember(words, filter, hints, stationsReady) {
        if (words.isEmpty() && !filter.active) null
        else ShownMessages(words, filter, if (hints) { message ->
            message.facts.joinToString(" ") { factText(context, it) } + if (stationsReady) " " + stations?.wordsOf(message) else ""
        } else null)
    }
    val picked = picker?.update(messages)
    val count = picked?.size ?: messages.size
    // Row index to session-list index, for either order.
    fun place(index: Int): Int = when {
        newestLast -> picked?.get(index) ?: index
        picked != null -> picked[picked.size - 1 - index]
        else -> messages.size - 1 - index
    }
    // The heading is outside the list. With newest last the items are rows (or the empty-state line).
    val lastIndex = (if (count == 0) 1 else 0) + count - 1
    val top = rememberListAtTop()
    val at = if (newestLast) rememberListAtNewest(lastIndex) else top
    val list = at.list
    ShareList(at, arrow)
    var first by remember { mutableStateOf(true) }
    LaunchedEffect(words, filter) {
        if (first) first = false else list.scrollToItem(if (newestLast) lastIndex.coerceAtLeast(0) else 0)
    }
    // After a jump, scroll the marked row into view (the arrows may have stepped to one off-screen).
    LaunchedEffect(reveal) {
        val target = marked
        if (!reveal || target == null) return@LaunchedEffect
        reveal = false
        val at = messages.indexOfLast { it === target }.takeIf { it >= 0 } ?: return@LaunchedEffect
        val shownAt = if (picked != null) picked.indexOf(at) ?: return@LaunchedEffect else at
        val row = if (newestLast) shownAt else count - 1 - shownAt
        // Newest first: the top anchor precedes the rows; near the top, go to the very top.
        val item = if (newestLast) row else row + 1
        if (list.layoutInfo.visibleItemsInfo.none { it.index == item }) list.scrollToItem(if (!newestLast && row < 3) 0 else item)
    }
    val currentWhole by rememberUpdatedState(wholeList)
    fun open(place: Int): OpenMessage {
        val list = messages
        return OpenMessage(messages[place], place, scope) { message ->
            decodeContents(message, decode, headers) {
                currentWhole()?.let { CapabilityExchange.answers(it, message) }?.takeIf { it.isNotEmpty() } ?: CapabilityExchange.answers(list, message)
            }
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val heading: @Composable () -> Unit = {
        Box(Modifier.fillMaxWidth()) {
            PageHeading("Signaling")
            Row(Modifier.align(Alignment.CenterEnd)) {
                RoundToggle(R.drawable.ic_search, listSearching, stringResource(R.string.modem_signalling_find)) {
                    listSearching = !listSearching
                    listFocusAsked = listSearching
                }
                RoundToggle(R.drawable.ic_filter, filter.active, stringResource(R.string.modem_signalling_filter)) { filtering = true }
            }
        }
    }
    val search: @Composable () -> Unit = {
        val focus = remember { FocusRequester() }
        AppTextField(
            listQuery, { listQuery = it }, stringResource(R.string.modem_signalling_find), Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 8.dp).focusRequester(focus),
            icon = R.drawable.ic_search,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            textStyle = AppType.sm,
            // Gone as soon as the field closes, so the count never shows the whole list's size.
            trailing = if (listQuery.isEmpty() || !listSearching) null else {
                {
                    Text(
                        count.toString(), style = AppType.xs.copy(fontFeatureSettings = "tnum"),
                        color = if (count == 0) colors.destructive else colors.mutedForeground, modifier = Modifier.padding(start = 8.dp),
                    )
                    Box(Modifier.padding(start = 4.dp).size(32.dp).pressable({ listQuery = "" }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                        AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.modem_signalling_clear))
                    }
                }
            },
        )
        // Focus only when the search is opened, not each time the field is composed again.
        LaunchedEffect(listFocusAsked) {
            if (listFocusAsked) {
                focus.requestFocus()
                listFocusAsked = false
            }
        }
    }
    val markInk = colors.foreground.copy(alpha = if (colors.isDark) 0.11f else 0.07f)
    val rows: LazyListScope.() -> Unit = {
        if (messages.isEmpty()) {
            item { Text(stringResource(R.string.modem_signalling_empty), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) }
        } else if (count == 0) {
            item { Text(stringResource(R.string.modem_signalling_no_match), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) }
        }
        // Keyed by session-list index: the helper's own message numbers restart whenever it does.
        items(count, key = { place(it) }) { index ->
            val at = place(index)
            val message = messages[at]
            val openIt = {
                stepping.job?.cancel()
                tab = firstTab
                opened = open(at)
                marked = message
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(if (message === marked) Modifier.drawBehind { markRow(markInk) } else Modifier)
                    .clickable(null, pressTint(MarkRow), onClick = openIt)
                    .padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LayerTag(message.layer)
                Text(
                    when (message.uplink) {
                        true -> "↑"
                        false -> "↓"
                        null -> "·"
                    },
                    style = AppType.smSemibold, color = if (message.uplink == true) colors.amber else colors.brandBlue, modifier = Modifier.width(12.dp), textAlign = TextAlign.Center,
                )
                Column(Modifier.weight(1f)) {
                    if (hints && message.facts.isNotEmpty()) {
                        // Hints follow the name and wrap below it; the time stays last. With 2 dp padding a
                        // hint is as tall as the name's line, so the row keeps its plain height. The name's
                        // 1 dp end padding puts the first hint 5 dp from it.
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(message.line, style = AppType.smMedium, color = ModemInk.value, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 1.dp))
                            val found = remember(message, stations) { message.facts.map { stations?.of(it, message.at, written = true).orEmpty() } }
                            message.facts.forEachIndexed { index, fact ->
                                val lines = if (found[index].any { it != null } || fact.kind in LONG_FACTS) 2 else 1
                                Box(Modifier.padding(vertical = 2.dp)) { FactChip(fact, factTextHidingIds(context, fact, found[index]), lines) }
                            }
                        }
                    } else {
                        Text(message.line, style = AppType.smMedium, color = ModemInk.value, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Text(clock(message.at), style = AppType.monoXs.copy(fontWeight = FontWeight(400)), color = colors.mutedForeground)
                }
            }
            Hairline(colors.border.copy(alpha = colors.border.alpha * ROW_LINE))
        }
    }
    val searchField: @Composable () -> Unit = {
        AnimatedVisibility(listSearching, enter = SearchIn, exit = SearchOut) { search() }
    }
    // Sessions run to thousands of messages, hence a draggable scrollbar. The heading and search stay pinned in both
    // orders, so they are at hand anywhere in the list.
    PinnedHeadList(list, padding, {
        heading()
        searchField()
    }, {
        // Newest first: the thin first item that keeps the list following new rows (rememberListAtTop); 0 dp would
        // count as scrolled past.
        if (!newestLast) item(key = "top") { Spacer(Modifier.height(1.dp)) }
        rows()
    }, Modifier.listScrollbar(list))

    val counted = remember { KindCounts() }
    GlassModalSheet(filtering, { filtering = false }, cornerRadius = 14.dp) {
        // Per-kind counts, including kinds missing from the catalogue; counted only while the sheet is open.
        val counts = counted.update(messages)
        val tree = remember(counts.keys) { L3Kinds.tree(counts.keys) }
        var open by remember { mutableStateOf(emptySet<String>()) }
        fun flip(id: String) {
            open = if (id in open) open - id else open + id
        }
        fun change(next: L3Filter) = hiddenKinds.set(next.hidden)
        var kindQuery by remember { mutableStateOf("") }
        val kindWords = remember(kindQuery) { L3Kinds.words(kindQuery) }
        val found = remember(tree, kindWords) { L3Kinds.find(tree, kindWords) }
        val finding = kindWords.isNotEmpty()
        var searchFocused by remember { mutableStateOf(false) }
        val kindList = rememberLazyListState()
        LaunchedEffect(kindWords) { kindList.scrollToItem(0) }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.modem_signalling_filter), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.weight(1f))
            AppButton(stringResource(R.string.modem_filter_clear_all), { change(L3Filter.NONE) }, kind = ButtonKind.GHOST, height = 36.dp, enabled = !filter.showsOnly(tree, emptyList()))
            AppButton(stringResource(R.string.action_reset), { change(L3Filter(emptySet())) }, kind = ButtonKind.GHOST, height = 36.dp, enabled = filter.active)
        }
        KindSearch(
            kindQuery, { kindQuery = it }, found.size.takeIf { finding },
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp).onFocusChanged { searchFocused = it.isFocused },
        ) { keyboard?.hide() }
        Hairline(colors.border)
        FilterTemplates(filter, tree, templates) { change(L3Filter(it.hidden)) }
        // While searching, the list keeps at least its height from before, so the sheet's top (and the field) stays put
        // as results change; only the keyboard moves it.
        var restHeight by remember { mutableIntStateOf(0) }
        val holding = finding || (searchFocused && WindowInsets.isImeVisible)
        val density = LocalDensity.current
        LazyColumn(
            Modifier
                .weight(1f, fill = false)
                .animateContentSize(tween(OPEN_MS, easing = OpenEase))
                .onSizeChanged { if (!holding) restHeight = it.height }
                .heightIn(min = if (holding) with(density) { restHeight.toDp() } else 0.dp),
            state = kindList,
            contentPadding = PaddingValues(bottom = 8.dp),
        ) {
            if (finding) {
                if (found.isEmpty()) {
                    item(key = "found-none") {
                        Text(
                            stringResource(R.string.modem_filter_no_match), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center,
                            modifier = Modifier.animateItem(OpenFade, OpenMove, CloseFade).fillMaxWidth().padding(vertical = 14.dp),
                        )
                    }
                } else {
                    item(key = "found-all") {
                        val tick = filter.tick(found)
                        FoundAllRow(
                            tick, filter.showsOnly(tree, found), Modifier.animateItem(OpenFade, OpenMove, CloseFade),
                            onTick = { change(if (tick == Tick.ON) filter.hiding(tree, found) else filter.showing(tree, found)) },
                        ) { change(L3Filter.only(tree, found)) }
                    }
                    items(found.size, key = { "found|" + found[it].id }) { index ->
                        val kind = found[index]
                        val shown = !filter.hides(kind)
                        FoundRow(kind, counts[kind] ?: 0, shown, Modifier.animateItem(OpenFade, OpenMove, CloseFade)) {
                            change(if (shown) filter.hiding(tree, listOf(kind)) else filter.showing(tree, listOf(kind)))
                        }
                    }
                }
            } else {
                for (group in tree) {
                    val groupOpen = group.group.name in open
                    item(key = group.group.name) {
                        FilterRow(0, group.group.title, group.kinds.sumOf { counts[it] ?: 0 }, filter.tick(group.kinds), groupOpen, { flip(group.group.name) }, Modifier.animateItem(OpenFade, OpenMove, CloseFade)) { change(filter.toggle(group)) }
                    }
                    if (!groupOpen) continue
                    for (sub in group.subs) {
                        // IMS has no channels: its methods sit directly under the group.
                        val level = if (sub.title.isEmpty()) 1 else 2
                        val subOpen = sub.title.isEmpty() || sub.wildcard in open
                        if (sub.title.isNotEmpty()) {
                            item(key = sub.wildcard) {
                                FilterRow(1, sub.title, sub.kinds.sumOf { counts[it] ?: 0 }, filter.tick(sub.kinds), subOpen, { flip(sub.wildcard) }, Modifier.animateItem(OpenFade, OpenMove, CloseFade)) { change(filter.toggle(group, sub)) }
                            }
                        }
                        if (!subOpen) continue
                        items(sub.kinds.size, key = { sub.kinds[it].id }) { index ->
                            val kind = sub.kinds[index]
                            val toggle = { change(filter.toggle(group, sub, kind)) }
                            FilterRow(level, kind.name, counts[kind] ?: 0, if (filter.hides(kind)) Tick.OFF else Tick.ON, null, toggle, Modifier.animateItem(OpenFade, OpenMove, CloseFade), toggle)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
    }

    // Message search state, kept across messages.
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var focusAsked by remember { mutableStateOf(false) }
    val shown = remember { mutableStateOf<OpenMessage?>(null) }
    opened?.let { shown.value = it }
    // Text too long for the clipboard, pending LongCopySheet.
    var tooLong by remember { mutableStateOf<LongCopy?>(null) }
    // The message whose combinations are being shared, and what ComboShareSheet gets for it.
    var sharing by remember { mutableStateOf<OpenMessage?>(null) }
    var shared by remember { mutableStateOf<SharedCombos?>(null) }
    val app = stringResource(R.string.app_name)
    // Steps go in time order through the messages the search and filter leave. The next message is shown once decoded
    // (or after DECODE_WAIT_MS) so the sheet takes its height in one go.
    var forward by remember { mutableStateOf(true) }
    fun neighbour(from: OpenMessage, later: Boolean): Int? = when {
        // The list now belongs to another session (the other SIM, an opened log).
        messages.getOrNull(from.place) !== from.message -> null
        picked != null -> picked.beside(from.place, later)
        else -> (from.place + if (later) 1 else -1).takeIf { it in messages.indices }
    }
    fun go(later: Boolean) {
        // Tapped again before the previous step landed: continue from its target.
        val now = opened ?: return
        val from = stepping.target?.takeIf { stepping.job?.isActive == true } ?: now
        val target = open(neighbour(from, later) ?: return)
        stepping.job?.cancel()
        stepping.target = target
        stepping.job = scope.launch {
            withTimeoutOrNull(DECODE_WAIT_MS) { target.decoding.join() }
            if (opened == null) return@launch
            forward = later
            opened = target
            marked = target.message
        }
    }
    fun moveTo(message: L3Message) {
        val at = messages.indexOfLast { it === message }
        if (at >= 0) kept = KeptList(messages, at, momentMessages)
        reveal = true
        onMoment(message.at)
    }
    fun close() {
        val last = opened ?: return
        opened = null
        if (follow) moveTo(last.message)
    }
    val openSite = LocalOpenFileSite.current
    val openStation: ((FileMatch) -> Unit)? = openSite?.let { open ->
        { match ->
            close()
            open(match)
        }
    }
    GlassModalSheet(opened != null, ::close, cornerRadius = 14.dp, tall = true) {
        val view = shown.value ?: return@GlassModalSheet
        val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        Row(Modifier.fillMaxWidth().padding(end = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // The start padding is inside the animation so the title slides to the sheet's edge, like the body.
            AnimatedContent(view, Modifier.weight(1f), transitionSpec = { screenChange(forward) }, contentAlignment = Alignment.CenterStart, label = "message-title") { open ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LayerTag(open.message.layer)
                    Text(open.message.name, style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            val finding = searching && !view.shows(tab)
            // No gap between the two: the share button folds to nothing without the row's spacing jumping at the end.
            Row(verticalAlignment = Alignment.CenterVertically) {
                AnimatedVisibility(view.shows(tab) && view.decoded?.overview != null, enter = ShareIn, exit = ShareOut, label = "message-share") {
                    RoundToggle(R.drawable.ic_share, false, stringResource(R.string.modem_caps_share)) { sharing = view }
                }
                RoundToggle(R.drawable.ic_search, finding, stringResource(R.string.modem_signalling_search)) {
                    if (finding) {
                        searching = false
                    } else {
                        searching = true
                        tab = MessageTab.FIELDS
                        focusAsked = true
                    }
                }
            }
        }
        Hairline(colors.border)
        fun copy(message: L3Message, text: String, notice: Int = R.string.modem_copied) {
            if (copied(context, message.name, text)) {
                Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
            } else {
                tooLong = LongCopy(message, text)
            }
        }
        AnimatedContent(view, Modifier.weight(1f, fill = false), transitionSpec = { screenChange(forward) }, label = "message") { open ->
            Column(Modifier.fillMaxWidth()) {
                MessageBody(open, tab, { tab = it }, searching, query, { query = it }, focusAsked, { focusAsked = false }, zoom, bytes, stations, openStation) { text ->
                    copy(open.message, text, R.string.modem_signalling_bytes_copied)
                }
            }
        }
        if (!keyboard) {
            Spacer(Modifier.height(10.dp))
            MessageButtons(
                before = neighbour(view, later = false)?.let { { go(later = false) } },
                after = neighbour(view, later = true)?.let { { go(later = true) } },
                onMoment = {
                    opened = null
                    moveTo(view.message)
                },
                onCopy = { copy(view.message, copyText(context, view, view.shows(tab), bytes.value, stations)) },
            )
        } else {
            Spacer(Modifier.height(8.dp))
        }
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
    }
    // Built off the main thread (a reading unpacked, network names loaded); the last one stays while the sheet slides out.
    val currentOrigin by rememberUpdatedState(originOf)
    val currentContainers by rememberUpdatedState(containersOf)
    LaunchedEffect(sharing) {
        val open = sharing ?: return@LaunchedEffect
        val overview = open.decoded?.overview ?: return@LaunchedEffect
        if (shared?.open === open) return@LaunchedEffect
        shared = withContext(Dispatchers.IO) {
            val (set, source) = capabilityShare(context, app, open.message, overview, currentOrigin(open.message), currentContainers)
            SharedCombos(open, set, source)
        }
    }
    // Composed after the message sheet so they draw above it and Back closes them first.
    ComboShareSheet(sharing != null && shared?.open === sharing, { sharing = null }, shared?.set, shared?.open?.combos, emptyList(), shared?.source)
    LongCopySheet(tooLong, { tooLong = null }, logs)
}

/** A UE Capability's combinations ready for ComboShareSheet. */
private class SharedCombos(val open: OpenMessage, val set: CaComboSet, val source: ComboSource)

/**
 * A message open in the sheet: its [place] in the session list and its contents once decoded (off the main thread;
 * the schemas load on first use). Keeps them while sliding out for the next one.
 */
@Stable
private class OpenMessage(val message: L3Message, val place: Int, scope: CoroutineScope, contents: suspend (L3Message) -> Decoded) {
    /** Null while decoding. */
    var decoded by mutableStateOf<Decoded?>(null)
        private set

    val decoding: Job = scope.launch { decoded = contents(message) }

    val hasOverview: Boolean get() = message.facts.isNotEmpty() || decoded?.overview != null || decoded?.carriers != null

    /** The combination list in view on the overview (ComboTabs), for sharing. */
    var combos by mutableStateOf<ComboShown?>(null)

    /** True if the overview, not the fields, shows on [tab]. */
    fun shows(tab: MessageTab): Boolean = hasOverview && tab == MessageTab.OVERVIEW
}

/**
 * A list (signalling messages or events) as it was when the page jumped to the moment of its item [at]. [before] is the
 * moment list at the time of the jump: it remains the page's list until the new one is computed off the main thread,
 * and may lack the item if that is later, shown only because an earlier jump kept the list.
 */
internal class KeptList<T>(val list: List<T>, val at: Int, private val before: List<T>? = null) {
    /** True while [moment] (items up to the page's moment) is [before] or a prefix of this list with the item. */
    fun holds(moment: List<T>): Boolean =
        moment === list || moment === before || moment.size in at + 1..list.size && moment[moment.size - 1] === list[moment.size - 1]
}

/** Facts that rarely fit one line. */
private val LONG_FACTS = setOf(FactKind.MEASURES, FactKind.LOOK_FOR_NR, FactKind.PUBLIC_WARNING_TEXT)

/** The message an arrow step waits to show until it is decoded. */
private class Stepping {
    var target: OpenMessage? = null
    var job: Job? = null
}

/** How long an arrow waits for decoding; a slower message (a UE capability) comes in before its fields. */
private const val DECODE_WAIT_MS = 120L

/**
 * Decodes the fields plus an overview where there is one (UE capability combinations with the rest of their exchange
 * from [answers], named carriers).
 */
private suspend fun decodeContents(message: L3Message, decode: (L3Message) -> AsnNode?, headers: Boolean, answers: () -> List<L3Message>): Decoded = withContext(Dispatchers.Default) {
    val node = decode(message)
    val overview = if (CapabilityCombos.isCapability(message)) {
        node?.let { tree -> CapabilityCombos.of(tree, answers().map { other -> CapabilityCombos.Answer(other) { decode(other) } }) }?.takeIf { !it.empty }
    } else {
        null
    }
    val carriers = if (MessageCarriers.isCandidate(message)) node?.let { MessageCarriers.of(message, it) } else null
    // Identities as numbers, not bit strings (ReadableTree); the overviews read the raw tree.
    val fields = node?.let(com.efira.app.modem.asn1.ReadableTree::of)?.text().orEmpty()
    // Log header only when fields decoded, so an undecoded message still shows as undecoded.
    val header = if (headers && fields.isNotEmpty()) com.efira.app.modem.qc.MessageHeaders.of(message)?.text() else null
    Decoded(if (header != null) "$header\n$fields" else fields, overview, carriers)
}

/**
 * Clipboard text: the overview as text when it is shown, else the fields, with the bytes if they are unfolded ([bytes])
 * or there are no fields.
 */
private fun copyText(context: android.content.Context, open: OpenMessage, showOverview: Boolean, bytes: Boolean, stations: MessageStations?): String {
    val message = open.message
    val overview = open.decoded?.overview
    val carriers = open.decoded?.carriers
    if (showOverview) {
        return buildList {
            add(message.name)
            message.facts.forEach { fact ->
                add(factText(context, fact))
                val found = stations?.of(fact, message.at).orEmpty()
                if (found.any { it != null }) fact.cells.forEachIndexed { index, cell -> add("  " + stationLine(context, fact, cell, found[index])) }
            }
            if (overview != null) {
                overviewLines(context, overview, message.at).forEach { (title, value) -> add("$title: $value") }
                add(combosText(overview.lte, overview.endc, overview.nrca))
            }
            if (carriers != null) add(MessageCarriers.text(carriers))
        }.joinToString("\n")
    }
    // The bytes get their own "Bytes" heading (English, like the fields) so that, pasted, they don't read as the
    // last field's value.
    val fields = open.decoded?.text?.ifEmpty { null }
    val hex = if (bytes || fields == null) hexDump(message.pdu) else ""
    return listOfNotNull(message.name, fields, hex.ifEmpty { null }?.let { "Bytes\n$it" }).joinToString("\n\n")
}

/**
 * Most characters put on the clipboard. The clip crosses a binder transaction (1 MB max, two bytes per char) both
 * ways; a full UE Capability Information (1.27 MB on an SM8850) throws TransactionTooLargeException.
 */
private const val CLIP_MAX = 200_000

/** Puts [text] on the clipboard; false if it is too long or the system refused it. */
private fun copied(context: Context, label: String, text: String): Boolean {
    if (text.length > CLIP_MAX) return false
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
    return try {
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    } catch (_: RuntimeException) {
        false
    }
}

/** A message whose text was too long for the clipboard, to be shared or saved as a file. */
private class LongCopy(val message: L3Message, val text: String)

/** Text file name without ".txt": message name and time, e.g. "UE Capability Information 2026-12-04 17-08-49". */
private fun textFileName(message: L3Message): String {
    val name = message.name.replace(Regex("[^A-Za-z0-9 ._-]+"), "_").trim().ifEmpty { "message" }
    return "$name ${SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date(message.at))}"
}

@Composable
private fun LongCopySheet(copy: LongCopy?, onDismiss: () -> Unit, logs: LogStore) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Kept while the sheet animates away.
    val shown = remember { mutableStateOf<LongCopy?>(null) }
    copy?.let { shown.value = it }
    // File size and log folder, computed off the main thread (the first folder lookup creates it).
    var size by remember { mutableStateOf<Long?>(null) }
    var where by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val appFolder = stringResource(R.string.modem_copy_app_folder)
    LaunchedEffect(copy) {
        if (copy == null) return@LaunchedEffect
        size = null
        size = withContext(Dispatchers.Default) { copy.text.toByteArray().size.toLong() }
        where = withContext(Dispatchers.IO) { runCatching { logs.folderName() }.getOrNull() } ?: appFolder
    }
    GlassModalSheet(copy != null, onDismiss, cornerRadius = 14.dp) {
        val view = shown.value ?: return@GlassModalSheet
        Text(
            stringResource(R.string.modem_copy_too_long), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
        )
        Hairline(colors.border)
        Column(Modifier.padding(top = 4.dp, bottom = 10.dp)) {
            FileWayRow(R.drawable.ic_share, stringResource(R.string.modem_copy_share_file), size?.let { android.text.format.Formatter.formatShortFileSize(context, it) }, busy = false, enabled = !saving) {
                onDismiss()
                scope.launch { shareAsFile(context, view.message, view.text) }
            }
            FileWayRow(R.drawable.ic_download, stringResource(R.string.modem_copy_save_file), where, busy = saving, enabled = !saving) {
                saving = true
                scope.launch {
                    try {
                        val place = withContext(Dispatchers.IO) { logs.saveText(textFileName(view.message), view.text) } ?: appFolder
                        Toast.makeText(context, context.getString(R.string.modem_copy_saved, place), Toast.LENGTH_SHORT).show()
                        onDismiss()
                    } catch (wrong: Exception) {
                        if (wrong is kotlinx.coroutines.CancellationException) throw wrong
                        Toast.makeText(context, context.getString(R.string.modem_copy_save_failed, wrong.message ?: wrong.javaClass.simpleName), Toast.LENGTH_LONG).show()
                    } finally {
                        saving = false
                    }
                }
            }
        }
    }
}

@Composable
private fun FileWayRow(icon: Int, title: String, note: String?, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(if (enabled) onClick else ({}), shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(icon, tint = colors.foreground, size = 18.dp)
        Text(title, style = AppType.smMedium, color = colors.foreground, maxLines = 1)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            AnimatedContent(busy to note, transitionSpec = { fadeIn(tween(OPEN_MS)) togetherWith fadeOut(tween(OPEN_MS)) }, contentAlignment = Alignment.CenterEnd, label = "file-way") { (spinning, fact) ->
                if (spinning) Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) { Spinner(colors.mutedForeground) }
                // A long folder path keeps its end, which names it.
                else Text(fact.orEmpty(), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.StartEllipsis, textAlign = TextAlign.End)
            }
        }
    }
}

/** Shares the text as a file via cache/share, the FileProvider path Info's combinations also use. */
private suspend fun shareAsFile(context: Context, message: L3Message, text: String) {
    try {
        val file = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "share").apply { mkdirs() }
            // Keep only the newest share: the app that got the previous one has read it by now.
            dir.listFiles()?.forEach { it.delete() }
            File(dir, "${textFileName(message)}.txt").apply { writeText(text) }
        }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .also { it.clipData = ClipData.newRawUri(file.name, uri) }
        context.startActivity(Intent.createChooser(send, context.getString(R.string.modem_caps_share)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (wrong: Exception) {
        if (wrong is kotlinx.coroutines.CancellationException) throw wrong
        Toast.makeText(context, context.getString(R.string.modem_caps_share_failed, wrong.message ?: wrong.javaClass.simpleName), Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun ColumnScope.MessageBody(
    open: OpenMessage,
    tab: MessageTab,
    onTab: (MessageTab) -> Unit,
    searching: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    focusAsked: Boolean,
    onFocused: () -> Unit,
    zoom: Stored<Float>,
    bytes: Stored<Boolean>,
    stations: MessageStations?,
    onStation: ((FileMatch) -> Unit)?,
    onCopyBytes: (String) -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    val message = open.message
    val own = remember(message, stations) { stations?.of(message) }
    val found = remember(message, stations) { message.facts.map { stations?.of(it, message.at).orEmpty() } }
    val hex = remember(message) { hexDump(message.pdu) }
    val fields = open.decoded?.text
    val overview = open.decoded?.overview
    val carriers = open.decoded?.carriers
    val showOverview = open.shows(tab)
    val finding = searching && !showOverview
    val facts = listOfNotNull(
        clock(message.at),
        when (message.uplink) {
            true -> "Uplink"
            false -> "Downlink"
            null -> null
        },
        message.channel,
        message.arfcn?.let { "${it} / PCI ${hideId(message.pci)}" + own?.let { at -> " (${hideIdsIn(stationLabelHidingSite(at))})" }.orEmpty() },
        message.inside,
        message.detail,
        "${message.pdu.size}\u00A0B",
    )
    Text(facts.joinToString(" · "), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
    if (open.hasOverview) {
        Segmented(
            listOf(Segment(MessageTab.OVERVIEW, "Overview"), Segment(MessageTab.FIELDS, "Fields")),
            tab, onTab, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
        )
    }
    // Fields and bytes form one document so they share the sheet's height, one search and one zoom; it is drawn line
    // by line, so even thousands of capability lines fit. The bytes fold under their heading, unless there is nothing
    // else to show: an undecoded message.
    val bytesTitle = "${stringResource(R.string.modem_signalling_bytes)} · ${message.pdu.size}\u00A0B"
    val unfolded by bytes.state.collectAsState()
    val folds = !fields.isNullOrEmpty() && message.pdu.isNotEmpty()
    // SIP is flat text, one header per line: lines wrap rather than scroll sideways.
    val flat = message.layer == L3Layer.SIP
    val doc = remember(fields, hex, bytesTitle, flat, folds) {
        buildList {
            if (!fields.isNullOrEmpty()) {
                fields.lineSequence().forEach { add(DocLine(it, flat = flat)) }
                if (!folds) add(DocLine(""))
            }
            add(DocLine(bytesTitle, heading = true, folds = folds))
            hex.lineSequence().forEach { add(DocLine(it)) }
        }
    }
    // Folded bytes are not searched. They come last, so folding them leaves the fields' matches numbered as they were.
    val matches = remember(doc, query, finding, unfolded) {
        if (!finding) return@remember emptyList()
        findMatches(if (folds && !unfolded) doc.subList(0, doc.indexOfFirst { it.folds }) else doc, query)
    }
    var chosen by remember(doc, query) { mutableIntStateOf(0) }
    val current = chosen.coerceIn(0, matches.lastIndex.coerceAtLeast(0))
    var reveal by remember { mutableIntStateOf(0) }
    // A lambda, not `::step` on a local function: such references compare equal whatever they capture, so Compose
    // would keep the first one (with no matches) and the arrows and Enter would do nothing.
    val step: (Int) -> Unit = { by ->
        if (matches.isNotEmpty()) {
            chosen = (current + by).mod(matches.size)
            reveal++
        }
    }
    // Keyed on what is shown, not the tab: an overview arriving with the decoding replaces the placeholder without a
    // slide, and the search switching to the fields when they already show moves nothing.
    AnimatedContent(
        tab, Modifier.weight(1f, fill = false),
        transitionSpec = { tabChange(toFields = targetState == MessageTab.FIELDS) },
        contentKey = { open.shows(it) },
        label = "message-tab",
    ) { shownTab ->
        Column(Modifier.fillMaxWidth()) {
            if (open.shows(shownTab)) {
                // The capability lists scroll by themselves.
                Column(if (overview == null) Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()) else Modifier) {
                    if (message.facts.isNotEmpty()) FactsOverview(message.facts.map { it to factTextHidingIds(context, it) }, found, onStation)
                    if (carriers != null) CarriersOverview(carriers, message.arfcn)
                }
                if (overview != null) CapabilityOverview(overview, message.at) { open.combos = it }
            } else {
                FieldsPane(fields, finding, query, onQuery, focusAsked, onFocused, matches, current, reveal, step, doc, unfolded, bytes::set, if (hex.isNotEmpty()) ({ onCopyBytes(hex) }) else null, zoom)
            }
        }
    }
}

@Composable
private fun ColumnScope.FieldsPane(
    fields: String?,
    finding: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    focusAsked: Boolean,
    onFocused: () -> Unit,
    matches: List<TextMatch>,
    current: Int,
    reveal: Int,
    step: (Int) -> Unit,
    doc: List<DocLine>,
    unfolded: Boolean,
    onUnfold: (Boolean) -> Unit,
    onCopyBytes: (() -> Unit)?,
    zoom: Stored<Float>,
) {
    val colors = appColors
    AnimatedVisibility(finding, enter = SearchIn, exit = SearchOut) {
        val focus = remember { FocusRequester() }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            AppTextField(
                query, onQuery, stringResource(R.string.modem_signalling_search), Modifier.weight(1f).focusRequester(focus),
                icon = R.drawable.ic_search,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSearch = { step(1) }),
                textStyle = AppType.sm,
                // Gone as soon as the search closes, so a red 0 never flashes.
                trailing = if (query.isEmpty() || !finding) null else {
                    {
                        Text(
                            if (matches.isEmpty()) "0" else "${current + 1}/${matches.size}",
                            style = AppType.xs.copy(fontFeatureSettings = "tnum"),
                            color = if (matches.isEmpty()) colors.destructive else colors.mutedForeground,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                },
            )
            SearchStep(R.string.modem_signalling_search_previous, up = true, enabled = matches.size > 1) { step(-1) }
            SearchStep(R.string.modem_signalling_search_next, up = false, enabled = matches.size > 1) { step(1) }
        }
        // Focus only when the search is opened, not with every message opened while it is on.
        LaunchedEffect(focusAsked) {
            if (focusAsked) {
                focus.requestFocus()
                onFocused()
            }
        }
    }
    if (fields == null) {
        Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Spinner(colors.mutedForeground, 12.dp)
            Text(stringResource(R.string.modem_signalling_decoding), style = AppType.xs, color = colors.mutedForeground)
        }
    } else if (fields.isEmpty()) {
        Text(stringResource(R.string.modem_signalling_raw), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
    }
    // Nothing to show yet: only a folded heading.
    if (fields == null && !unfolded) return
    MessageText(doc, zoom.value, zoom::set, matches, current, reveal, unfolded, onUnfold, onCopyBytes, Modifier.weight(1f, fill = false).padding(horizontal = 16.dp))
}

/** [before] and [after] are null at the list's ends. The copy button drops its label when both labels don't fit. */
@Composable
private fun MessageButtons(before: (() -> Unit)?, after: (() -> Unit)?, onMoment: () -> Unit, onCopy: () -> Unit) {
    val moment = stringResource(R.string.modem_replay_moment)
    val copy = stringResource(R.string.modem_copy)
    val measurer = rememberTextMeasurer()
    val wordStyle = AppType.base.copy(fontWeight = FontWeight(600))
    val words = remember(moment, copy, wordStyle, measurer) { listOf(moment, copy).sumOf { measurer.measure(it, wordStyle, softWrap = false, maxLines = 1).size.width } }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
        val room = maxWidth - SHEET_BUTTON * 2 - SHEET_BUTTON_GAP * 3
        // Both labels plus each button's 20 dp icon, icon gap and side padding; 2 dp for rounding.
        val both = with(LocalDensity.current) { words.toDp() } + (20.dp + SHEET_BUTTON_ICON_GAP + SHEET_BUTTON_SIDE * 2) * 2 + 2.dp
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(SHEET_BUTTON_GAP)) {
            SheetIconButton(R.drawable.ic_arrow_left, stringResource(R.string.modem_signalling_search_previous), before)
            AppButton(
                moment, onMoment, Modifier.weight(1f), kind = ButtonKind.OUTLINE, height = SHEET_BUTTON, icon = R.drawable.ic_lock,
                iconGap = SHEET_BUTTON_ICON_GAP, contentPadding = PaddingValues(horizontal = SHEET_BUTTON_SIDE),
            )
            if (both <= room) {
                AppButton(
                    copy, onCopy, kind = ButtonKind.OUTLINE, height = SHEET_BUTTON, icon = R.drawable.ic_copy,
                    iconGap = SHEET_BUTTON_ICON_GAP, contentPadding = PaddingValues(horizontal = SHEET_BUTTON_SIDE),
                )
            } else {
                SheetIconButton(R.drawable.ic_copy, copy, onCopy)
            }
            SheetIconButton(R.drawable.ic_arrow_right, stringResource(R.string.modem_signalling_search_next), after)
        }
    }
}

private val SHEET_BUTTON = 36.dp
private val SHEET_BUTTON_GAP = 6.dp
private val SHEET_BUTTON_SIDE = 10.dp
private val SHEET_BUTTON_ICON_GAP = 8.dp

/** Icon-only outline button like [AppButton]; disabled and faded while [onClick] is null. */
@Composable
private fun SheetIconButton(icon: Int, description: String, onClick: (() -> Unit)?) {
    val colors = appColors
    val shape = RoundedCornerShape(10.dp)
    val shown by animateFloatAsState(if (onClick != null) 1f else 0.4f, tween(OPEN_MS, easing = OpenEase), label = "arrow")
    Box(
        Modifier.size(SHEET_BUTTON).graphicsLayer { alpha = shown }
            .background(colors.background, shape).border(1.dp, colors.border, shape)
            .pressable(onClick ?: {}, enabled = onClick != null, shape = shape, pressedScale = 0.92f),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(icon, tint = colors.foreground, size = 20.dp, description = description)
    }
}

@Composable
private fun SearchStep(description: Int, up: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val shown by animateFloatAsState(if (enabled) 1f else 0.3f, tween(OPEN_MS, easing = OpenEase), label = "search-step")
    Box(Modifier.size(36.dp).pressable(onClick, enabled = enabled, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(
            R.drawable.ic_chevron_up,
            Modifier.graphicsLayer {
                rotationZ = if (up) 0f else 180f
                alpha = shown
            },
            tint = appColors.foreground, size = 20.dp, description = stringResource(description),
        )
    }
}

@Composable
internal fun RoundToggle(icon: Int, active: Boolean, description: String, onClick: () -> Unit) {
    val colors = appColors
    Box(
        Modifier.size(36.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f).then(if (active) Modifier.background(colors.primary.copy(alpha = 0.14f), CircleShape) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(icon, tint = if (active) colors.primary else colors.mutedForeground, size = 18.dp, description = description)
    }
}

/** Open/close timing: 200 ms with the app's ease-out curve, cubic-bezier(0, 0, .2, 1). */
private const val OPEN_MS = 200
private val OpenEase = CubicBezierEasing(0f, 0f, 0.2f, 1f)
private val OpenFade = tween<Float>(OPEN_MS, easing = OpenEase)
private val OpenMove = tween<IntOffset>(OPEN_MS, easing = OpenEase)
private val CloseFade = tween<Float>(150, easing = OpenEase)
private val SearchIn = expandVertically(tween(OPEN_MS, easing = OpenEase), expandFrom = Alignment.Top) + fadeIn(tween(OPEN_MS, easing = OpenEase))
private val SearchOut = shrinkVertically(tween(160, easing = OpenEase), shrinkTowards = Alignment.Top) + fadeOut(tween(120))
private val ShareIn = expandHorizontally(tween(OPEN_MS, easing = OpenEase), expandFrom = Alignment.End) + fadeIn(tween(OPEN_MS, easing = OpenEase))
private val ShareOut = shrinkHorizontally(tween(160, easing = OpenEase), shrinkTowards = Alignment.End) + fadeOut(tween(120))

/** Tab transition matching CapsPage's PartSwitch; the fields tab lies to the right. */
private fun tabChange(toFields: Boolean): ContentTransform {
    val side = if (toFields) 1 else -1
    val enter = fadeIn(tween(220, delayMillis = 50)) + slideInHorizontally(tween(280, easing = FastOutSlowInEasing)) { side * it / 14 }
    val exit = fadeOut(tween(120)) + slideOutHorizontally(tween(200)) { -side * it / 28 }
    return ContentTransform(enter, exit, sizeTransform = SizeTransform(clip = true) { _, _ -> tween(300, easing = FastOutSlowInEasing) })
}

/** A filter row at [level] 0 (group), 1 (protocol or channel; IMS methods) or 2 (kind). */
@Composable
private fun FilterRow(level: Int, title: String, count: Int, tick: Tick, expanded: Boolean?, onRow: () -> Unit, modifier: Modifier, onTick: () -> Unit) {
    val colors = appColors
    Column(modifier) {
        // Indent 24 dp per level (the chevron's width), so a name lines up under its parent's.
        Row(
            Modifier.fillMaxWidth().height(46.dp).pressable(onRow, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp + 24.dp * level, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (expanded != null) {
                val turn by animateFloatAsState(if (expanded) 0f else 180f, tween(OPEN_MS, easing = OpenEase), label = "chevron")
                Box(Modifier.width(24.dp), contentAlignment = Alignment.CenterStart) {
                    AppIcon(R.drawable.ic_chevron_up, Modifier.graphicsLayer { rotationZ = turn }, tint = colors.mutedForeground, size = 16.dp)
                }
            }
            val ink by animateColorAsState(if (tick == Tick.OFF) colors.mutedForeground else colors.foreground, tween(OPEN_MS, easing = OpenEase), label = "filter-row")
            Text(
                title,
                style = when (level) {
                    0 -> AppType.smSemibold
                    1 -> if (expanded != null) AppType.smMedium else AppType.sm
                    else -> AppType.sm
                },
                color = ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            if (count > 0) Text(count.toString(), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp))
            Box(Modifier.size(44.dp).pressable(onTick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                TickBox(tick == Tick.ON, partly = tick == Tick.SOME)
            }
        }
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.5f), Modifier.padding(start = 16.dp + 24.dp * level.coerceAtMost(1)))
    }
}

/** The filter's search of message kinds; [found] is how many it finds, null while it has no words. */
@Composable
private fun KindSearch(query: String, onQuery: (String) -> Unit, found: Int?, modifier: Modifier, onDone: () -> Unit) {
    val colors = appColors
    // The last count stays while it fades out.
    val count = remember { intArrayOf(0) }
    if (found != null) count[0] = found
    AppTextField(
        query, onQuery, stringResource(R.string.modem_filter_find), modifier.fillMaxWidth(),
        icon = R.drawable.ic_search,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onSearch = { onDone() }),
        textStyle = AppType.sm,
        trailing = {
            AnimatedVisibility(found != null, enter = fadeIn(OpenFade) + expandHorizontally(tween(OPEN_MS, easing = OpenEase)), exit = fadeOut(CloseFade) + shrinkHorizontally(tween(OPEN_MS, easing = OpenEase))) {
                Text(
                    count[0].toString(), style = AppType.xs.copy(fontFeatureSettings = "tnum"),
                    color = if (count[0] == 0) colors.destructive else colors.mutedForeground, modifier = Modifier.padding(start = 8.dp),
                )
            }
            AnimatedVisibility(query.isNotEmpty(), enter = fadeIn(OpenFade) + expandHorizontally(tween(OPEN_MS, easing = OpenEase)), exit = fadeOut(CloseFade) + shrinkHorizontally(tween(OPEN_MS, easing = OpenEase))) {
                Box(Modifier.padding(start = 4.dp).size(32.dp).pressable({ onQuery("") }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.modem_signalling_clear))
                }
            }
        },
    )
}

/** The found kinds' common row: [tick] is theirs together, [only] whether nothing else is shown. */
@Composable
private fun FoundAllRow(tick: Tick, only: Boolean, modifier: Modifier, onTick: () -> Unit, onOnly: () -> Unit) {
    val colors = appColors
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().height(46.dp).pressable(onTick, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.modem_filter_found_all), style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            val faded by animateFloatAsState(if (only) 0.4f else 1f, tween(OPEN_MS, easing = OpenEase), label = "found-only")
            Text(
                stringResource(R.string.modem_filter_only), style = AppType.smMedium, color = colors.primary, maxLines = 1,
                modifier = Modifier.graphicsLayer { alpha = faded }.pressable(onOnly, enabled = !only, shape = RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
            )
            Box(Modifier.size(44.dp).pressable(onTick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                TickBox(tick == Tick.ON, partly = tick == Tick.SOME)
            }
        }
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.5f), Modifier.padding(start = 16.dp))
    }
}

/** A found kind: its name over its group and protocol or channel, which tell apart kinds of the same name. */
@Composable
private fun FoundRow(kind: L3Kind, count: Int, shown: Boolean, modifier: Modifier, onTick: () -> Unit) {
    val colors = appColors
    val ink by animateColorAsState(if (shown) colors.foreground else colors.mutedForeground, tween(OPEN_MS, easing = OpenEase), label = "found-row")
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().height(52.dp).pressable(onTick, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(kind.name, style = AppType.sm, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (kind.sub.isEmpty()) kind.group.title else "${kind.group.title} · ${kind.sub}",
                    style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (count > 0) Text(count.toString(), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp))
            Box(Modifier.size(44.dp).pressable(onTick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                TickBox(shown)
            }
        }
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.5f), Modifier.padding(start = 16.dp))
    }
}

/**
 * Indices of the messages that pass the search and filter. The session list only grows (a held page sees a prefix),
 * so an update scans only new messages; a shorter or different list (other SIM, new session) starts over.
 */
private class ShownMessages(private val words: List<String>, private val filter: L3Filter, private val factsText: ((L3Message) -> String)?) {
    private var places = IntArray(256)
    private var count = 0
    private var looked = 0
    private var last: L3Message? = null

    fun update(messages: List<L3Message>): Picked {
        if (messages.size < looked || (looked > 0 && messages[looked - 1] !== last)) {
            // A new array, so earlier Picked results keep theirs.
            places = IntArray(256)
            count = 0
            looked = 0
        }
        for (index in looked until messages.size) {
            val message = messages[index]
            val facts = if (factsText == null || words.isEmpty() || message.facts.isEmpty()) null else factsText(message)
            if (filter.hides(L3Kinds.of(message)) || !L3Kinds.matches(message, words, facts)) continue
            if (count == places.size) places = places.copyOf(count * 2)
            places[count++] = index
        }
        looked = messages.size
        last = messages.lastOrNull()
        return Picked(places, count)
    }
}

/** A snapshot of the first [size] picked indices; entries below [size] never change, new ones only append. */
private class Picked(private val places: IntArray, val size: Int) {
    operator fun get(index: Int): Int = places[index]

    /** Position of [place] among the picked, oldest first; null if not picked. */
    fun indexOf(place: Int): Int? = java.util.Arrays.binarySearch(places, 0, size, place).takeIf { it >= 0 }

    /** The picked index after [place] (before it if not [later]); null past either end. */
    fun beside(place: Int, later: Boolean): Int? {
        // Binary search for the first picked index not below [place].
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (places[middle] < place) low = middle + 1 else high = middle
        }
        val index = if (!later) low - 1 else if (low < size && places[low] == place) low + 1 else low
        return if (index in 0 until size) places[index] else null
    }
}

/** The open row's outline, which a press on any row takes too ([pressTint]). */
private val MarkRow: androidx.compose.ui.graphics.drawscope.DrawScope.(Color) -> Unit = { markRow(it) }

private fun androidx.compose.ui.graphics.drawscope.DrawScope.markRow(ink: Color) {
    val side = 6.dp.toPx()
    drawRoundRect(ink, Offset(-side, 0f), Size(size.width + side * 2, size.height), CornerRadius(8.dp.toPx()))
}

/** Message counts per kind, updated incrementally like [ShownMessages]. */
private class KindCounts {
    private val counts = HashMap<L3Kind, Int>()
    private var handed: Map<L3Kind, Int> = emptyMap()
    private var looked = 0
    private var last: L3Message? = null

    fun update(messages: List<L3Message>): Map<L3Kind, Int> {
        if (messages.size < looked || (looked > 0 && messages[looked - 1] !== last)) {
            counts.clear()
            looked = 0
        }
        if (looked == messages.size) return handed
        for (index in looked until messages.size) {
            val kind = L3Kinds.of(messages[index])
            counts[kind] = (counts[kind] ?: 0) + 1
        }
        looked = messages.size
        last = messages.lastOrNull()
        // A copy on each change, so the map the sheet was drawn with stays as it was.
        handed = HashMap(counts)
        return handed
    }
}

private enum class MessageTab { OVERVIEW, FIELDS }

/** A decoded message: fields as text, the UE Capability overview, the carriers a SIB or reconfiguration names. */
private class Decoded(val text: String, val overview: CapabilityCombos.Overview?, val carriers: List<NamedCarrier>?)

/** Carriers named by a SIB or reconfiguration; the LTE one on the message's own channel ([own]) is highlighted. */
@Composable
private fun CarriersOverview(carriers: List<NamedCarrier>, own: Int?) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((title, weight) in CARRIER_COLUMNS) {
            Text(if (title.isEmpty()) stringResource(R.string.modem_band) else title, style = AppType.px11, color = colors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weight))
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).background(colors.foreground.copy(alpha = 0.05f), RoundedCornerShape(10.dp))) {
        carriers.forEachIndexed { index, carrier ->
            if (index > 0) Hairline(colors.border.copy(alpha = colors.border.alpha * 0.5f))
            val mine = carrier.rat == com.efira.app.modem.Rat.LTE && carrier.channel == own
            val ink = if (mine) colors.foreground else colors.foreground.copy(alpha = if (colors.isDark) 0.78f else 0.72f)
            val values = listOf(
                MessageCarriers.label(carrier),
                carrier.channel.toString(),
                carrier.widthMhz?.let(MessageCarriers::number) ?: "–",
                carrier.priority?.let(MessageCarriers::number) ?: "–",
                carrier.source,
            )
            Row(Modifier.fillMaxWidth().padding(vertical = 7.dp, horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                values.forEachIndexed { column, value ->
                    Text(
                        value,
                        style = AppType.sm.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight(if (mine && column < 2) 600 else 400)),
                        color = if (column == values.lastIndex) colors.mutedForeground else ink,
                        textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(CARRIER_COLUMNS[column].second),
                    )
                }
            }
        }
    }
}

/** [CarriersOverview] column titles and weights; the empty first title becomes the translated band label. */
private val CARRIER_COLUMNS = listOf("" to 0.8f, "ARFCN" to 1.2f, "MHz" to 0.7f, "Prio" to 0.7f, "" to 0.9f).let { columns ->
    columns.mapIndexed { index, column -> if (index == 4) "From" to column.second else column }
}

/** Summary lines of a UE Capability overview, shared by the sheet, the copied text and Info's CA (CapsSent). */
internal fun overviewLines(context: android.content.Context, overview: CapabilityCombos.Overview, at: Long): List<Pair<String, String>> = buildList {
    add(context.getString(R.string.modem_capinfo_containers) to overview.containers.joinToString(" · "))
    if (overview.joined.isNotEmpty()) {
        add(context.getString(R.string.modem_capinfo_joined) to overview.joined.joinToString(" · ") { joined ->
            val apart = joined.message.at - at
            val gap = kotlin.math.abs(apart).let { if (it < 1_000) "$it ms" else "%.1f s".format(Locale.US, it / 1_000.0) }
            context.getString(if (apart < 0) R.string.modem_capinfo_earlier else R.string.modem_capinfo_later, joined.names.joinToString(", "), gap)
        })
    }
    val asked = listOf(overview.requestedLte.joinToString(" ") { "B$it" }, overview.requestedNr.joinToString(" ") { "n$it" }).filter { it.isNotEmpty() }
    if (asked.isNotEmpty()) add(context.getString(R.string.modem_capinfo_requested) to asked.joinToString(" · "))
    if (overview.categoryDl != null || overview.categoryUl != null) {
        add(context.getString(R.string.modem_capinfo_category) to listOfNotNull(overview.categoryDl?.let { "DL $it" }, overview.categoryUl?.let { "UL $it" }).joinToString(" · "))
    }
    val qam1024 = listOf(
        overview.qam1024Lte.joinToString(" ") { "B$it" },
        overview.qam1024.joinToString(" ") { "n$it" },
        overview.qam1024TwoLayers.takeIf { it.isNotEmpty() }?.let { bands -> context.getString(R.string.modem_capinfo_1024qam_two, bands.joinToString(" ") { "n$it" }) }.orEmpty(),
    ).filter { it.isNotEmpty() }
    if (qam1024.isNotEmpty()) add(context.getString(R.string.modem_capinfo_1024qam) to qam1024.joinToString(" · "))
    val counts = listOfNotNull(overview.lte?.let { "LTE CA ${it.size}" }, overview.endc?.let { "EN-DC ${it.size}" }, overview.nrca?.let { "NR CA ${it.size}" })
    add(context.getString(R.string.modem_caps_combos) to counts.joinToString(" · "))
}

/**
 * UE Capability overview: the combinations as the message and the rest of its exchange have them, so the same for every
 * modem. The list of the message's own first container opens first.
 */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.CapabilityOverview(overview: CapabilityCombos.Overview, at: Long, onShown: (ComboShown) -> Unit) {
    val context = LocalContext.current
    val lines = remember(overview) { overviewLines(context, overview, at) }
    val fold = rememberComboFold()
    Column(Modifier.fillMaxWidth().folding(fold).padding(top = 4.dp)) {
        for ((title, value) in lines) CapsLine(title, value)
        Text(stringResource(R.string.modem_capinfo_note), style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
    }
    val first = when {
        "eutra" in overview.rats -> ComboKind.LTE
        "eutra-nr" in overview.rats -> ComboKind.ENDC
        else -> ComboKind.NRCA
    }
    ComboTabs(overview.lte, overview.endc, overview.nrca, fold = fold, onShown = onShown, first = first)
}

/** Hex dump, 16 bytes per line. */
private fun hexDump(bytes: ByteArray): String = bytes.asList().chunked(16).joinToString("\n") { line -> line.joinToString(" ") { "%02x".format(it) } }

@Composable
private fun LayerTag(layer: L3Layer) {
    val colors = appColors
    val tint: Color = when (layer) {
        L3Layer.LTE_RRC -> colors.brandBlue
        L3Layer.NR_RRC -> colors.destructive
        L3Layer.LTE_EMM, L3Layer.NR_MM -> colors.primary
        L3Layer.LTE_ESM, L3Layer.NR_SM -> colors.emerald
        L3Layer.SIP -> colors.amber
        L3Layer.GSM_RR, L3Layer.GSM_RMAC, L3Layer.UMTS_RRC -> colors.mutedForeground
        L3Layer.CDMA_1X, L3Layer.EVDO -> colors.amber
        L3Layer.GMM, L3Layer.GSM_MM -> colors.primary
        L3Layer.GSM_SM, L3Layer.GSM_CC, L3Layer.SMS, L3Layer.SS -> colors.emerald
        L3Layer.LPP, L3Layer.ULP -> colors.primary
        L3Layer.PC5_RRC -> colors.brandBlue
    }
    Box(Modifier.width(44.dp).height(26.dp).background(tint.copy(alpha = if (colors.isDark) 0.3f else 0.16f), RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
        Text(layer.label, style = AppType.px10.copy(fontWeight = FontWeight(700)), color = if (colors.isDark) colors.foreground else tint, maxLines = 1)
    }
}

@Composable
internal fun EventsPage(
    /** The session's events up to the page's moment. */
    momentEvents: List<ModemEvent>,
    onMoment: (Long) -> Unit,
    padding: PaddingValues = ListPagePadding,
    newestLast: Boolean = false,
    /** As in SignallingPage. */
    arrow: (ListAt, Boolean) -> Unit = { _, _ -> },
) {
    val colors = appColors
    var marked by remember { mutableStateOf<ModemEvent?>(null) }
    // The marked row with its text unclipped; a second press on it clips it again.
    var open by remember { mutableStateOf<ModemEvent?>(null) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    // As in SignallingPage, after a jump the list keeps later events until the page moves on (see KeptList).
    var kept by remember { mutableStateOf<KeptList<ModemEvent>?>(null) }
    val keep = kept?.takeIf { it.holds(momentEvents) }
    if (kept != null && keep == null) SideEffect { kept = null }
    // Frozen while a long screenshot scrolls so arriving events do not shift rows between captured frames.
    val captured = longScreenshotTaken()
    val frozen = remember { arrayOfNulls<List<ModemEvent>>(1) }
    val liveEvents = keep?.list ?: momentEvents
    if (!captured) frozen[0] = null else if (frozen[0] == null) frozen[0] = liveEvents
    val events = frozen[0] ?: liveEvents
    val runs = remember(events) { secondRuns(events) }
    val markInk = colors.foreground.copy(alpha = if (colors.isDark) 0.11f else 0.07f)
    val rows: LazyListScope.() -> Unit = {
        // Newest first: as in SignallingPage, without it the list stays on the second it opened on.
        if (!newestLast) item(key = "top") { Spacer(Modifier.height(1.dp)) }
        if (events.isEmpty()) {
            item { Text(stringResource(R.string.modem_events_empty), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) }
        }
        val count = runs.size - 1
        for (r in 0 until count) {
            // Runs and the events in them both in the list's order. Keys are session indices; a heading keeps its run's
            // oldest, so a run growing at its newer end keeps its heading.
            val run = if (newestLast) r else count - 1 - r
            val from = runs[run]
            val to = runs[run + 1]
            // Unpinned during a long screenshot so second headings do not stamp over rows at stitch seams.
            if (captured) item(key = "s$from", contentType = "second") { SecondHeading(events[from].at, to - from) }
            else stickyHeader(key = "s$from", contentType = "second") { SecondHeading(events[from].at, to - from) }
            items(to - from, key = { if (newestLast) from + it else to - 1 - it }, contentType = { "event" }) { i ->
                val index = if (newestLast) from + i else to - 1 - i
                val event = events[index]
                EventRow(
                    event, event === marked, event === open, markInk,
                    onPress = {
                        kept = KeptList(events, index, momentEvents)
                        open = if (open === event) null else event
                        marked = event
                        onMoment(event.at)
                    },
                    onSized = { intoView, height ->
                        // An opened row grown under the bars scrolls up above the list's bottom padding.
                        if (open === event) scope.launch {
                            val under = with(density) { padding.calculateBottomPadding().toPx() }
                            intoView.bringIntoView(Rect(0f, 0f, 1f, height + under))
                        }
                    },
                )
            }
        }
        // Not with newest last: the last item must be an event so rememberListAtNewest can tell it is in view.
        if (!newestLast) item { Spacer(Modifier.height(4.dp)) }
    }
    // Pinned in both orders: sticky headings stick to the list's top edge, which must be below the heading and the
    // panel, not under them.
    val at = if (newestLast) {
        // Rows: the headings and events, or the single empty-state line.
        rememberListAtNewest((if (events.isEmpty()) 1 else 0) + events.size + runs.size - 2)
    } else rememberListAtTop()
    ShareList(at, arrow)
    PinnedHeadList(at.list, padding, { PageHeading("Events") }, rows, Modifier.listScrollbar(at.list))
}

/** Where each run of events within one clock second starts in [events], then events.size. */
private fun secondRuns(events: List<ModemEvent>): IntArray {
    val starts = IntArray(events.size + 1)
    var n = 0
    for (i in events.indices) if (i == 0 || events[i].at / 1000 != events[i - 1].at / 1000) starts[n++] = i
    starts[n++] = events.size
    return starts.copyOf(n)
}

/** A run's heading: its second, and how many events it holds when more than one. */
@Composable
private fun SecondHeading(at: Long, events: Int) {
    val colors = appColors
    val fill = colors.background
    Row(
        Modifier
            .fillMaxWidth()
            // Wider than the row by the outline's reach (markRow), so a marked row passing under it stays hidden.
            .drawBehind { drawRect(fill, Offset(-6.dp.toPx(), 0f), Size(size.width + 12.dp.toPx(), size.height)) }
            .padding(top = 8.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(at)), style = EventMono, color = ModemInk.value)
        if (events > 1) Text(events.toString(), style = EventMonoLight, color = colors.mutedForeground)
        Hairline(colors.border.copy(alpha = colors.border.alpha * ROW_LINE), Modifier.weight(1f))
    }
}

/**
 * An event under its second's heading: the milliseconds, the name (red when it failed) and the detail; an app line
 * shows its text in place of the name, whole.
 */
@Composable
private fun EventRow(event: ModemEvent, marked: Boolean, open: Boolean, markInk: Color, onPress: () -> Unit, onSized: (BringIntoViewRequester, Int) -> Unit) {
    val colors = appColors
    val intoView = remember { BringIntoViewRequester() }
    val lines = if (open) Int.MAX_VALUE else 1
    Row(
        Modifier
            .fillMaxWidth()
            .bringIntoViewRequester(intoView)
            // Outside the size animation's clip: the outline and the press tint reach past the row's sides.
            .then(if (marked) Modifier.drawBehind { markRow(markInk) } else Modifier)
            .clickable(null, pressTint(MarkRow), onClick = onPress)
            .then(if (LocalPageResizing.current) Modifier else Modifier.animateContentSize(tween(OPEN_MS, easing = OpenEase)) { _, size -> onSized(intoView, size.height) })
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // By baseline: the mono digits' ascent is shorter than the name font's, so top alignment lifts them. A minimum,
        // not a width: with a large system font the digits outgrow 36 dp, and every row's grow alike.
        Text("." + (event.at % 1000).toString().padStart(3, '0'), Modifier.widthIn(min = 36.dp).alignByBaseline(), style = EventMonoLight, color = colors.mutedForeground, maxLines = 1, softWrap = false)
        Column(Modifier.weight(1f).alignByBaseline()) {
            val appText = event.detail?.takeIf { event.title == ModemSession.APP_TITLE }
            if (appText != null) {
                Text(hideIdsIn(appText), style = EventText, color = ModemInk.value)
            } else {
                Text(event.title, style = EventName, color = if (failed(event.title)) colors.destructive else ModemInk.value, maxLines = lines, overflow = TextOverflow.Ellipsis)
                event.detail?.let { Text(hideIdsIn(it), style = EventDetail, color = colors.mutedForeground, maxLines = lines, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}

// Events' text a step over the list styles: sm 14 → 15 sp, xs 12 → 13, monoXs 11 → 12, line heights alike.
private val EventText = AppType.sm.copy(fontSize = 15.sp, lineHeight = 21.sp)
private val EventName = EventText.copy(fontWeight = FontWeight(500))
private val EventDetail = AppType.xs.copy(fontSize = 13.sp, lineHeight = 17.sp)
private val EventMono = AppType.monoXs.copy(fontSize = 12.sp, lineHeight = 17.sp)
private val EventMonoLight = EventMono.copy(fontWeight = FontWeight(400))

/** …_Failure, …_Reject, NR_RACH_Aborted, RRC_Connection_Abnormal_Release, LTE_ESM_Timer_Expiry, script step failures. */
private fun failed(title: String) =
    title.endsWith("Failure") || title.contains("Reject") || title.endsWith("Aborted") || title.contains("Abnormal") || title.endsWith("Expiry")

/**
 * A list page with a pinned heading. The side padding is inside the list so that [listModifier]'s scrollbar sits next
 * to the rows.
 */
@Composable
private fun PinnedHeadList(list: LazyListState, padding: PaddingValues, head: @Composable () -> Unit, rows: LazyListScope.() -> Unit, listModifier: Modifier = Modifier) {
    val direction = LocalLayoutDirection.current
    val start = padding.calculateStartPadding(direction)
    val end = padding.calculateEndPadding(direction)
    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
        Column(Modifier.padding(start = start, end = end)) { head() }
        // The bottom padding is read at layout time (RoomPadding), not here.
        val under = remember(padding, start) { RoomPadding(start, 0.dp) { padding.calculateBottomPadding() } }
        LazyColumn(listModifier.fillMaxWidth().weight(1f), state = list, contentPadding = under, content = rows)
    }
}
