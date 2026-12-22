package com.efira.app.ui.speedtest

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.runtime.DisposableEffect
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.speedtest.ActiveStep
import com.efira.app.speedtest.CallPhase
import com.efira.app.speedtest.EchoTest
import com.efira.app.speedtest.Iperf2
import com.efira.app.speedtest.Iperf3
import com.efira.app.speedtest.LocalNetwork
import com.efira.app.speedtest.Phase
import com.efira.app.speedtest.RunEnd
import com.efira.app.speedtest.Script
import com.efira.app.speedtest.ScriptRun
import com.efira.app.speedtest.ScriptState
import com.efira.app.speedtest.ScriptStep
import com.efira.app.speedtest.Scripts
import com.efira.app.speedtest.SpeedOptions
import com.efira.app.speedtest.SpeedServer
import com.efira.app.speedtest.SpeedUnit
import com.efira.app.speedtest.StepKind
import com.efira.app.speedtest.StepResult
import com.efira.app.speedtest.VoiceCalls
import com.efira.app.speedtest.grouped
import com.efira.app.speedtest.pathLabel
import com.efira.app.speedtest.ungrouped
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.ProgressLine
import com.efira.app.ui.components.pressable
import com.efira.app.ui.modem.ChoicePill
import com.efira.app.ui.settings.CardRows
import com.efira.app.ui.settings.Group
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.StackedRow
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.settings.RowTitleStyle
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** [depth] sets the slide direction between screens; [path] leads to a group (empty for the script itself). */
private sealed class Screen(val depth: Int) {
    data object Home : Screen(0)
    data class Editor(val id: String, val path: List<Int>) : Screen(1 + 3 * path.size)
    data class Run(val at: Long) : Screen(1)
    data class Kinds(val id: String, val path: List<Int>) : Screen(2 + 3 * path.size)
    data class Step(val id: String, val path: List<Int>, val added: Boolean = false) : Screen(3 * path.size)
}

/** Every change made here is saved immediately. */
@Composable
internal fun ScriptsPage(
    services: EfiraApp.Services,
    onCollapse: () -> Unit,
) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp
    val colors = appColors
    val context = LocalContext.current
    val scripts = services.scripts
    val list by scripts.scripts.collectAsStateWithLifecycle()
    val runs by scripts.runs.collectAsStateWithLifecycle()
    val state by scripts.state.collectAsStateWithLifecycle()
    val unit = services.speedTests.options.collectAsStateWithLifecycle().value.unit
    val source = services.modem.state.collectAsStateWithLifecycle().value.source
    val rooted = source?.rooted == true
    // Only these modems can be restarted.
    val restarts = source == com.efira.app.modem.SourceKind.QUALCOMM || source == com.efira.app.modem.SourceKind.SHANNON
    // Moving mobile data to a SIM needs root or Shizuku.
    val simSwitch = remember(rooted) { com.efira.app.modem.SimControl(context.applicationContext).route() != com.efira.app.modem.SimControl.Route.NONE }
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    // Deletion waits for the rows' fold-away animation (delayed by [foldAfter] ms); leaving the page deletes at once.
    var leaving by remember { mutableStateOf(emptySet<String>()) }
    var foldAfter by remember { mutableStateOf(0) }
    LaunchedEffect(leaving) {
        if (leaving.isEmpty()) return@LaunchedEffect
        delay((foldAfter + ROW_FOLD_MS).toLong())
        scripts.delete(leaving)
        leaving = emptySet()
        foldAfter = 0
    }
    val pending by rememberUpdatedState(leaving)
    DisposableEffect(Unit) { onDispose { if (pending.isNotEmpty()) scripts.delete(pending) } }
    fun deleteScripts(ids: Set<String>, after: Int) {
        foldAfter = after
        leaving = leaving + ids
    }
    // A new script left without steps is discarded.
    var fresh by rememberSaveable { mutableStateOf<String?>(null) }
    val start = rememberStart(services)

    fun back() {
        when (val now = screen) {
            is Screen.Step -> screen = Screen.Editor(now.id, now.path.dropLast(1))
            is Screen.Kinds -> screen = Screen.Editor(now.id, now.path)
            is Screen.Editor -> if (now.path.isNotEmpty()) {
                screen = Screen.Editor(now.id, now.path.dropLast(1))
            } else {
                val script = list.firstOrNull { it.id == now.id }
                if (now.id == fresh && script != null && script.steps.isEmpty()) scripts.delete(now.id)
                fresh = null
                screen = Screen.Home
            }
            else -> screen = Screen.Home
        }
    }
    BackHandler(screen != Screen.Home) { back() }

    fun newScript() {
        val script = Script(Script.newId(), context.getString(R.string.script_name_default, list.size + 1))
        scripts.save(script)
        fresh = script.id
        screen = Screen.Editor(script.id, emptyList())
    }

    fun added(list: List<Script>) {
        if (list.size == 1) screen = Screen.Editor(list.single().id, emptyList()) else toastAdded(context, list)
    }

    fun paste() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        val list = text?.let(scripts::import).orEmpty()
        if (list.isEmpty()) Toast.makeText(context, R.string.script_paste_bad, Toast.LENGTH_SHORT).show() else added(list)
    }
    val openFile = rememberScriptFilePicker(scripts, ::added)

    val selected by scripts.selected.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().padding(top = 6.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.width(36.dp).height(4.dp).background(colors.mutedForeground.copy(alpha = 0.3f), RoundedCornerShape(2.dp)))
        }
        Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            TitleIcon(R.drawable.ic_arrow_down, stringResource(R.string.speed_collapse), onCollapse)
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(stringResource(R.string.script_title), style = AppType.xxl, color = colors.foreground, maxLines = 1)
                val line = if (state.running) "▶ ${state.script?.name.orEmpty()}" else (list.firstOrNull { it.id == selected } ?: list.firstOrNull())?.name.orEmpty()
                Text(line, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (screen == Screen.Home) {
                TitleIcon(R.drawable.ic_folder, stringResource(R.string.script_open_file), openFile)
                TitleIcon(R.drawable.ic_clipboard_paste, stringResource(R.string.script_paste), ::paste)
                TitleIcon(R.drawable.ic_plus, stringResource(R.string.script_new), ::newScript)
            }
        }
        AnimatedContent(
            screen,
            transitionSpec = { com.efira.app.ui.components.screenChange(forward = targetState.depth > initialState.depth) },
            contentKey = { it.toString() },
            label = "scripts-screen",
            modifier = Modifier.weight(1f),
        ) { shown ->
            // No background: screens are drawn on the page's glass.
            Column(Modifier.fillMaxSize()) {
                when (shown) {
                    Screen.Home -> ScriptList(
                        services, list, runs, state, unit, bottom, start, leaving, foldAfter,
                        onOpen = { screen = Screen.Editor(it, emptyList()) }, onRun = { screen = Screen.Run(it) }, onDelete = { deleteScripts(it, 0) },
                    )
                    is Screen.Editor -> list.firstOrNull { it.id == shown.id }?.let { script ->
                        LevelEditor(
                            services, script, shown.path, state, bottom, start, ::back,
                            onOpen = { path, group -> screen = if (group) Screen.Editor(script.id, path) else Screen.Step(script.id, path) },
                            onAdd = { screen = Screen.Kinds(script.id, shown.path) },
                            onMoved = { path -> screen = Screen.Editor(script.id, path) },
                            onDeleteScript = {
                                fresh = null
                                screen = Screen.Home
                                deleteScripts(setOf(script.id), FOLD_AFTER_BACK_MS)
                            },
                        ) {
                            fresh = null
                            screen = if (shown.path.isEmpty()) Screen.Home else Screen.Editor(script.id, shown.path.dropLast(1))
                        }
                    }
                    is Screen.Kinds -> list.firstOrNull { it.id == shown.id }?.let { script ->
                        KindPicker(rooted, restarts, simSwitch, shown.path.size < ScriptStep.MAX_DEPTH, bottom, ::back) { kind ->
                            val level = script.level(shown.path) ?: return@KindPicker
                            val server = services.speedTests.server().let { picked ->
                                if (kind == StepKind.UPLOAD && !picked.kind.uploads) SpeedServer.CLOUDFLARE else picked
                            }
                            scripts.save(script.withLevel(shown.path, level + ScriptStep.new(kind, server)))
                            val path = shown.path + level.size
                            screen = if (kind == StepKind.GROUP) Screen.Editor(script.id, path) else Screen.Step(script.id, path, added = true)
                        }
                    }
                    is Screen.Step -> list.firstOrNull { it.id == shown.id }?.let { script ->
                        script.stepAt(shown.path)?.let { step ->
                            StepEditor(services, script, shown.path, step, rooted, bottom, shown.added, ::back) { path -> screen = Screen.Step(script.id, path, shown.added) }
                        }
                    }
                    is Screen.Run -> runs.firstOrNull { it.startedAt == shown.at }?.let { run ->
                        RunPage(services, run, unit, bottom, ::back)
                    }
                }
            }
        }
    }
}

/**
 * Returns a starter that first asks for the permissions a script needs: the call permissions for its call steps, and
 * local network access when it may run over Wi-Fi with a step aimed at a local address ([LocalNetwork.inSteps]). The
 * run starts whatever the answer; a step without them fails alone and the rest go on.
 */
@Composable
private fun rememberStart(services: EfiraApp.Services): (String) -> Unit {
    val scripts = services.scripts
    val context = LocalContext.current.applicationContext
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        pending?.let(scripts::start)
        pending = null
    }
    return remember(scripts, launcher) {
        { id: String ->
            val script = scripts.scripts.value.firstOrNull { it.id == id }
            val ask = buildList {
                if (script != null && hasCalls(script.steps) && !scripts.callsPermitted()) addAll(VoiceCalls.PERMISSIONS)
                if (script != null && !script.cellularOnly && LocalNetwork.inSteps(script.steps) && !LocalNetwork.allowed(context)) {
                    add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                }
            }
            if (ask.isNotEmpty()) {
                pending = id
                launcher.launch(ask.toTypedArray())
            } else {
                scripts.start(id)
            }
        }
    }
}

private fun hasCalls(steps: List<ScriptStep>): Boolean = steps.any { it.kind.call || (it.kind == StepKind.GROUP && hasCalls(it.steps)) }

@Composable
private fun TitleIcon(icon: Int, description: String, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = appColors.foreground, size = 20.dp, description = description)
    }
}

@Composable
private fun BackRow(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).pressable(onBack, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_arrow_left, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.script_back))
        }
        Text(title, style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        actions()
    }
    Hairline(colors.border)
}

// ───────────────────────────── The list ─────────────────────────────

@Composable
private fun ScriptList(
    services: EfiraApp.Services,
    list: List<Script>,
    runs: List<ScriptRun>,
    state: ScriptState,
    unit: SpeedUnit,
    bottom: Dp,
    start: (String) -> Unit,
    /** Scripts being deleted; their rows fold away after [foldAfter] ms. */
    leaving: Set<String>,
    foldAfter: Int,
    onOpen: (String) -> Unit,
    onRun: (Long) -> Unit,
    onDelete: (Set<String>) -> Unit,
) {
    val colors = appColors
    val scripts = services.scripts
    var picking by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    fun endPicking() {
        picking = false
        picked = emptySet()
    }
    BackHandler(picking) { endPicking() }
    LaunchedEffect(list.isEmpty()) { if (list.isEmpty()) endPicking() }
    var sharing by remember { mutableStateOf<List<Script>?>(null) }
    ScriptShareSheet(sharing, {
        sharing = null
        endPicking()
    }, scripts)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = bottom)) {
        if (state.script != null) {
            Spacer(Modifier.height(4.dp))
            RunCard(services, state, unit)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Box(Modifier.weight(1f)) { Group(stringResource(R.string.script_saved_group)) }
            if (list.isNotEmpty()) {
                val all = picking && list.all { it.id in picked }
                HeadAction(stringResource(if (!picking) R.string.script_select else if (all) R.string.script_select_none else R.string.script_select_all)) {
                    when {
                        !picking -> picking = true
                        all -> picked = emptySet()
                        else -> picked = list.mapTo(LinkedHashSet()) { it.id }
                    }
                }
            }
        }
        if (list.isEmpty()) {
            Text(stringResource(R.string.script_none), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 4.dp))
        } else {
            CardRows {
                for (script in list) {
                    key(script.id) {
                        val kept = remember { MutableTransitionState(true) }
                        kept.targetState = script.id !in leaving
                        AnimatedVisibility(
                            kept,
                            exit = shrinkVertically(tween(ROW_FOLD_MS, delayMillis = foldAfter, easing = FastOutSlowInEasing)) +
                                fadeOut(tween(ROW_FOLD_MS / 2, delayMillis = foldAfter)),
                        ) {
                            val running = state.running && state.script?.id == script.id
                            val chosen = script.id in picked
                            fun flip() {
                                picked = if (chosen) picked - script.id else picked + script.id
                            }
                            Row(
                                Modifier.fillMaxWidth()
                                    .pressable(
                                        { if (picking) flip() else onOpen(script.id) }, shape = RectangleShape, pressedScale = 1f,
                                        onLongClick = {
                                            if (picking) {
                                                flip()
                                            } else {
                                                picking = true
                                                picked = setOf(script.id)
                                            }
                                        },
                                    )
                                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(script.name, style = RowTitleStyle, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(scriptLine(script), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (picking) {
                                    PickMark(chosen)
                                } else {
                                    PlayButton(running, enabled = running || (!state.running && script.leafCount > 0)) {
                                        if (running) scripts.stop() else start(script.id)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (picking) {
                Text(stringResource(R.string.script_picked, picked.size), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppButton(
                        stringResource(R.string.script_share),
                        { sharing = list.filter { it.id in picked } },
                        Modifier.weight(1f), kind = ButtonKind.OUTLINE, icon = R.drawable.ic_share, height = 38.dp, enabled = picked.isNotEmpty(),
                    )
                    AppButton(
                        stringResource(R.string.script_delete),
                        {
                            // A running script must be stopped before it is deleted.
                            if (state.running && picked.any { it == state.script?.id }) scripts.stop()
                            onDelete(picked)
                            endPicking()
                        },
                        Modifier.weight(1f), kind = ButtonKind.OUTLINE, icon = R.drawable.ic_delete, height = 38.dp, enabled = picked.isNotEmpty(),
                    )
                    Box(Modifier.size(38.dp).pressable(::endPicking, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                        AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 18.dp, description = stringResource(R.string.script_merge_cancel))
                    }
                }
            }
        }
        if (runs.isNotEmpty()) {
            Row(verticalAlignment = Alignment.Bottom) {
                Box(Modifier.weight(1f)) { Group(stringResource(R.string.script_runs_group)) }
                HeadAction(stringResource(R.string.script_runs_clear), scripts::clearRuns)
            }
            CardRows {
                for (run in runs) {
                    Row(
                        Modifier.fillMaxWidth().pressable({ onRun(run.startedAt) }, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(run.script, style = RowTitleStyle, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(runLine(run), style = AppType.xs, color = if (run.end == RunEnd.FAILED) colors.destructive else colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun HeadAction(text: String, onClick: () -> Unit) {
    Text(
        text, style = AppType.xsMedium, color = appColors.mutedForeground,
        modifier = Modifier.padding(bottom = 6.dp).pressable(onClick, shape = RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun PickMark(picked: Boolean) {
    val colors = appColors
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(24.dp)
                .then(if (picked) Modifier.background(colors.primary, CircleShape) else Modifier.border(1.5.dp, colors.mutedForeground.copy(alpha = 0.6f), CircleShape)),
            contentAlignment = Alignment.Center,
        ) {
            if (picked) AppIcon(R.drawable.ic_check, tint = colors.onPrimary, size = 14.dp)
        }
    }
}

@Composable
private fun PlayButton(running: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = appColors
    Box(
        Modifier.size(40.dp).padding(2.dp)
            .then(if (running) Modifier.border(1.dp, colors.border, CircleShape) else Modifier.background(colors.primary.copy(alpha = if (enabled) 1f else 0.35f), CircleShape))
            .pressable(onClick, enabled, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(
            if (running) R.drawable.ic_stop_circle else R.drawable.ic_play,
            tint = if (running) colors.foreground else colors.onPrimary, size = 18.dp,
            description = stringResource(if (running) R.string.script_stop else R.string.script_run),
        )
    }
}

@Composable
private fun RunCard(services: EfiraApp.Services, state: ScriptState, unit: SpeedUnit) {
    val colors = appColors
    val script = state.script ?: return
    val scripts = services.scripts
    val now by produceState(System.currentTimeMillis(), state.running) {
        while (state.running) {
            value = System.currentTimeMillis()
            delay(1000)
        }
        value = System.currentTimeMillis()
    }
    CardRows {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(script.name, style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    runningLine(state, if (state.running) now else state.endedAt),
                    style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1,
                )
            }
            if (state.running) {
                AppButton(stringResource(R.string.script_stop), scripts::stop, kind = ButtonKind.OUTLINE, icon = R.drawable.ic_stop_circle, height = 34.dp, iconGap = 6.dp, contentPadding = PaddingValues(horizontal = 12.dp))
            } else {
                Box(Modifier.size(36.dp).pressable(scripts::dismiss, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 18.dp, description = stringResource(R.string.script_close))
                }
            }
        }
        for (active in state.active) ActiveRow(active, unit)
        state.end?.let { end ->
            Text(
                endText(end, state.detail), style = AppType.sm,
                color = when (end) {
                    RunEnd.FAILED -> colors.destructive
                    RunEnd.LIMIT -> colors.amber
                    else -> colors.foreground
                },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        val shown = if (state.running) state.results.takeLast(RECENT).asReversed() else inOrder(state.results).take(DONE_SHOWN)
        for (result in shown) ResultRow(result, unit, showRound = script.repeat != 1)
    }
}

/** [now] null leaves out the elapsed time (the bar shows it separately). */
@Composable
private fun runningLine(state: ScriptState, now: Long?): String {
    val script = state.script ?: return ""
    return listOfNotNull(
        if (script.repeat > 1) stringResource(R.string.script_round_of, state.round, script.repeat) else if (script.repeat == 0) stringResource(R.string.script_round, state.round) else null,
        now?.let { clock(it - state.startedAt) },
        if (script.limitMb > 0) stringResource(R.string.script_traffic_of, bytesText(state.bytes), bytesText(script.limitMb * 1_000_000L)) else stringResource(R.string.script_traffic, bytesText(state.bytes)),
    ).joinToString(" · ")
}

@Composable
private fun ActiveRow(active: ActiveStep, unit: SpeedUnit) {
    val colors = appColors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val repeat = if (active.repeats > 1) " · ${active.repeat}/${active.repeats}" else ""
                Text("${active.key}. ${kindName(active.kind)}$repeat", style = AppType.smMedium, color = colors.foreground, maxLines = 1)
                val line = activeLine(active)
                if (line.isNotEmpty()) Text(line, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val (figure, figureUnit) = activeFigure(active, unit)
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(figure, style = AppType.lg.copy(fontFeatureSettings = "tnum"), color = colors.foreground, maxLines = 1)
                if (figureUnit.isNotEmpty()) Text(figureUnit, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(bottom = 2.dp))
            }
        }
        active.progress?.let { ProgressLine(it, if (active.waiting) colors.mutedForeground else colors.primary, colors.foreground.copy(alpha = 0.08f), Modifier.padding(top = 8.dp)) }
    }
}

@Composable
private fun activeLine(active: ActiveStep): String = listOfNotNull(
    if (active.waiting) stringResource(R.string.script_waiting) else null,
    active.target,
    active.phase?.let { phaseName(it) },
    active.call?.let { callPhaseName(it) },
    if (active.kind == StepKind.PING && active.sent > 0) stringResource(R.string.script_received, active.received, active.sent) else null,
).joinToString(" · ")

@Composable
private fun activeFigure(active: ActiveStep, unit: SpeedUnit): Pair<String, String> {
    val seconds = stringResource(R.string.speed_seconds_unit)
    val left = active.seconds?.let { s -> active.progress?.let { p -> ((1 - p) * s).toInt().coerceAtLeast(0).toString() } }
    return when {
        active.waiting || active.call != null -> (left ?: "…") to (if (left != null) seconds else "")
        active.liveBps != null && active.phase != Phase.PING -> (if (active.liveBps!! < 0) "…" else speedText(active.liveBps!!, unit)) to unitText(unit)
        active.pingMs != null -> msText(active.pingMs!!) to stringResource(R.string.speed_ms)
        active.seconds != null -> (left ?: "…") to seconds
        else -> "…" to ""
    }
}

@Composable
private fun ResultRow(result: StepResult, unit: SpeedUnit, showRound: Boolean, fullCell: Boolean = false) {
    val colors = appColors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${resultPlace(result, showRound)} ${kindName(result.kind)}" + (result.target?.let { " · $it" } ?: ""),
                style = AppType.sm, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            Text(resultFigure(result, unit), style = AppType.smMedium.copy(fontFeatureSettings = "tnum"), color = if (result.error != null) colors.destructive else colors.foreground, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
        }
        val setup = result.setupMs?.takeIf { result.kind.call }?.let { stringResource(R.string.script_setup_value, oneDecimal(it / 1000.0, 2)) }
        val detail = result.error?.let { error -> listOfNotNull(error, setup).joinToString(" · ") } ?: resultDetail(result, unit, cell = !fullCell)
        if (detail.isNotEmpty()) Text(detail, style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = if (result.error != null) colors.destructive else colors.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (fullCell && result.error == null) {
            result.cell?.let { cell -> Text("${cellTitle(cell)} · ${cellIdentity(cell)}", style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 2) }
        }
    }
}

private fun resultPlace(result: StepResult, showRound: Boolean): String =
    (if (showRound) "${result.round} › " else "") + pathLabel(result.path) + if (result.repeat > 1) "·${result.repeat}" else ""

// ───────────────────────────── A script or a group ─────────────────────────────

/** Edits a script ([path] empty) or one of its groups. */
@Composable
private fun ColumnScope.LevelEditor(
    services: EfiraApp.Services,
    script: Script,
    path: List<Int>,
    state: ScriptState,
    bottom: Dp,
    start: (String) -> Unit,
    onBack: () -> Unit,
    onOpen: (List<Int>, Boolean) -> Unit,
    onAdd: () -> Unit,
    onMoved: (List<Int>) -> Unit,
    onDeleteScript: () -> Unit,
    onDeleted: () -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    val scripts = services.scripts
    val level = script.level(path) ?: return
    val group = if (path.isEmpty()) null else script.stepAt(path)
    val parentPath = path.dropLast(1)
    val parent = if (path.isEmpty()) null else script.level(parentPath)
    val parentParallel = parentPath.isNotEmpty() && script.stepAt(parentPath)?.parallel == true
    val running = state.running && state.script?.id == script.id
    var picked by remember(path) { mutableStateOf(emptySet<Int>()) }
    fun save(change: Script) = scripts.save(change)
    fun saveGroup(change: ScriptStep) = save(script.withStep(path, change.sane(path.size - 1)))

    val title = if (group == null) script.name.ifBlank { stringResource(R.string.script_new) } else "${pathLabel(path)}. ${group.name.ifBlank { stringResource(R.string.script_kind_group) }}"
    var sharing by remember { mutableStateOf(false) }
    ScriptShareSheet(if (sharing) listOf(script) else null, { sharing = false }, scripts)
    BackRow(title, onBack) {
        if (group == null) {
            TitleIcon(R.drawable.ic_share, stringResource(R.string.script_share)) { sharing = true }
            TitleIcon(R.drawable.ic_delete, stringResource(R.string.script_delete)) {
                if (running) scripts.stop()
                onDeleteScript()
            }
        } else {
            val index = path.last()
            MoveIcons(index, parent?.lastIndex ?: 0) { to ->
                val list = parent!!.toMutableList()
                list.add(to, list.removeAt(index))
                save(script.withLevel(parentPath, list))
                onMoved(parentPath + to)
            }
            TitleIcon(R.drawable.ic_list, stringResource(R.string.script_ungroup)) {
                save(script.withLevel(parentPath, parent!!.ungrouped(index)))
                onDeleted()
            }
            TitleIcon(R.drawable.ic_delete, stringResource(R.string.script_delete)) {
                save(script.withStep(path, null))
                onDeleted()
            }
        }
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = bottom)) {
        Spacer(Modifier.height(10.dp))
        CardRows {
            if (group == null) {
                Box(Modifier.padding(12.dp)) {
                    AppTextField(script.name, { save(script.copy(name = it.take(60))) }, stringResource(R.string.script_name), Modifier.fillMaxWidth(), textStyle = AppType.sm)
                }
                SettingsRow(stringResource(R.string.script_repeat_loop), onClick = { save(script.copy(repeat = if (script.repeat == 0) 1 else 0)) }, switch = script.repeat == 0)
                if (script.repeat > 0) {
                    SettingsRow(stringResource(R.string.script_repeat), trailing = { NumberBox(script.repeat, 1..ScriptStep.MAX_REPEAT, { save(script.copy(repeat = it)) }) })
                }
                SettingsRow(stringResource(R.string.speed_option_cellular), onClick = { save(script.copy(cellularOnly = !script.cellularOnly)) }, switch = script.cellularOnly)
                SettingsRow(stringResource(R.string.script_limit), trailing = {
                    NumberBox(script.limitMb, 0..Script.MAX_LIMIT_MB, { save(script.copy(limitMb = it)) }, placeholder = stringResource(R.string.script_limit_none), width = 110.dp)
                })
            } else {
                Box(Modifier.padding(12.dp)) {
                    AppTextField(group.name, { saveGroup(group.copy(name = it.take(60))) }, stringResource(R.string.script_kind_group), Modifier.fillMaxWidth(), textStyle = AppType.sm)
                }
                SettingsRow(stringResource(R.string.script_parallel), onClick = { saveGroup(group.copy(parallel = !group.parallel)) }, switch = group.parallel)
                RepeatRows(group, ::saveGroup, together = path.last() > 0 && !parentParallel)
            }
        }
        Group(stringResource(R.string.script_steps))
        CardRows {
            level.forEachIndexed { index, step ->
                StepRow(
                    index, step, picked = index in picked, joined = group?.parallel != true,
                    onPick = { picked = if (index in picked) picked - index else picked + index },
                ) { onOpen(path + index, step.kind == StepKind.GROUP) }
            }
            Row(
                Modifier.fillMaxWidth().pressable(onAdd, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppIcon(R.drawable.ic_plus, tint = colors.primary, size = 18.dp)
                Text(stringResource(R.string.script_add_step), style = AppType.smMedium, color = colors.primary)
            }
        }
        if (picked.isNotEmpty()) {
            Text(stringResource(R.string.script_picked, picked.size), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppButton(stringResource(R.string.script_merge_sequence), {
                    save(script.withLevel(path, level.grouped(picked, parallel = false)))
                    picked = emptySet()
                }, Modifier.weight(1f), kind = ButtonKind.OUTLINE, height = 38.dp, contentPadding = PaddingValues(horizontal = 8.dp))
                AppButton(stringResource(R.string.script_merge_parallel), {
                    save(script.withLevel(path, level.grouped(picked, parallel = true)))
                    picked = emptySet()
                }, Modifier.weight(1f), kind = ButtonKind.OUTLINE, height = 38.dp, contentPadding = PaddingValues(horizontal = 8.dp))
                Box(Modifier.size(38.dp).pressable({ picked = emptySet() }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 18.dp, description = stringResource(R.string.script_merge_cancel))
                }
            }
        }
        if (group == null) {
            Spacer(Modifier.height(16.dp))
            AppButton(
                stringResource(if (running) R.string.script_stop else R.string.script_run),
                { if (running) scripts.stop() else start(script.id) },
                Modifier.fillMaxWidth(),
                kind = if (running) ButtonKind.OUTLINE else ButtonKind.PRIMARY,
                icon = if (running) R.drawable.ic_stop_circle else R.drawable.ic_play,
                enabled = running || (!state.running && script.leafCount > 0),
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun MoveIcons(index: Int, last: Int, onMove: (Int) -> Unit) {
    val colors = appColors
    if (index > 0) TitleIcon(R.drawable.ic_chevron_up, stringResource(R.string.script_move_up)) { onMove(index - 1) }
    if (index < last) {
        Box(Modifier.size(40.dp).pressable({ onMove(index + 1) }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_arrow_down, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.script_move_down))
        }
    }
}

@Composable
private fun RepeatRows(step: ScriptStep, save: (ScriptStep) -> Unit, together: Boolean) {
    SettingsRow(stringResource(R.string.script_repeat), trailing = { NumberBox(step.repeat, 1..ScriptStep.MAX_REPEAT, { save(step.copy(repeat = it)) }) })
    SettingsRow(stringResource(R.string.script_pause), trailing = {
        NumberBox(step.pause, 0..ScriptStep.MAX_SECONDS, { save(step.copy(pause = it)) }, placeholder = stringResource(R.string.script_none_short))
    })
    if (together) {
        SettingsRow(stringResource(R.string.script_together), onClick = { save(step.copy(together = !step.together)) }, switch = step.together)
    }
}

@Composable
private fun StepRow(index: Int, step: ScriptStep, picked: Boolean, joined: Boolean, onPick: () -> Unit, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(onClick, shape = RectangleShape, pressedScale = 1f).padding(start = 6.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).pressable(onPick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            val together = joined && step.together
            Box(
                Modifier.size(26.dp)
                    .background(if (picked) colors.primary else if (together) Color.Transparent else colors.foreground.copy(alpha = 0.07f), CircleShape)
                    .then(if (together && !picked) Modifier.border(1.dp, colors.border, CircleShape) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                if (picked) {
                    AppIcon(R.drawable.ic_check, tint = colors.onPrimary, size = 14.dp)
                } else {
                    Text((index + 1).toString(), style = AppType.xsSemibold.copy(fontFeatureSettings = "tnum"), color = colors.foreground)
                }
            }
        }
        Spacer(Modifier.width(4.dp))
        AppIcon(kindIcon(step.kind), tint = colors.mutedForeground, size = 16.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            val name = if (step.kind == StepKind.GROUP) step.name.ifBlank { kindName(step.kind) } else kindName(step.kind)
            Text(name, style = RowTitleStyle, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val line = listOfNotNull(stepLine(step).ifEmpty { null }, if (joined && step.together) stringResource(R.string.script_together) else null).joinToString(" · ")
            if (line.isNotEmpty()) Text(line, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
    }
}

/** Kinds that need root, the SIM switch or a modem restart are left out when the phone can't do them. */
@Composable
private fun ColumnScope.KindPicker(rooted: Boolean, restarts: Boolean, simSwitch: Boolean, canGroup: Boolean, bottom: Dp, onBack: () -> Unit, onPick: (StepKind) -> Unit) {
    val colors = appColors
    BackRow(stringResource(R.string.script_step_kind), onBack)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = bottom)) {
        val sections = listOf(
            R.string.script_kinds_data to listOf(StepKind.DOWNLOAD, StepKind.UPLOAD, StepKind.SPEEDTEST, StepKind.HTTP_GET, StepKind.HTTP_POST, StepKind.FTP_DOWNLOAD, StepKind.FTP_UPLOAD, StepKind.IPERF, StepKind.ECHO, StepKind.PING),
            R.string.script_kinds_voice to listOf(StepKind.CALL, StepKind.ANSWER),
            R.string.script_kinds_control to listOfNotNull(
                StepKind.WAIT,
                StepKind.DATA.takeIf { rooted },
                StepKind.DATA_SIM.takeIf { simSwitch },
                StepKind.AIRPLANE.takeIf { rooted },
                StepKind.RESTART.takeIf { restarts },
                StepKind.GROUP.takeIf { canGroup },
            ),
        )
        for ((title, kinds) in sections) {
            Group(stringResource(title))
            CardRows {
                for (kind in kinds) {
                    Row(
                        Modifier.fillMaxWidth().pressable({ onPick(kind) }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AppIcon(kindIcon(kind), tint = colors.mutedForeground, size = 18.dp)
                        Text(kindName(kind), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
        if (!rooted) Text(stringResource(R.string.script_root_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, top = 10.dp))
    }
}

// ───────────────────────────── A step ─────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.StepEditor(services: EfiraApp.Services, script: Script, path: List<Int>, step: ScriptStep, rooted: Boolean, bottom: Dp, added: Boolean, onBack: () -> Unit, onMoved: (List<Int>) -> Unit) {
    val colors = appColors
    val scripts = services.scripts
    val servers by services.speedTests.servers.collectAsStateWithLifecycle()
    val index = path.last()
    val parentPath = path.dropLast(1)
    val parent = script.level(parentPath) ?: return
    val parentParallel = parentPath.isNotEmpty() && script.stepAt(parentPath)?.parallel == true
    fun save(change: ScriptStep) = scripts.save(script.withStep(path, change.sane(path.size - 1)))
    BackRow("${pathLabel(path)}. ${kindName(step.kind)}", onBack) {
        MoveIcons(index, parent.lastIndex) { to ->
            val list = parent.toMutableList()
            list.add(to, list.removeAt(index))
            scripts.save(script.withLevel(parentPath, list))
            onMoved(parentPath + to)
        }
        TitleIcon(R.drawable.ic_delete, stringResource(R.string.script_delete)) {
            scripts.save(script.withStep(path, null))
            onBack()
        }
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = bottom)) {
        Spacer(Modifier.height(10.dp))
        when (step.kind) {
            StepKind.DOWNLOAD, StepKind.UPLOAD, StepKind.SPEEDTEST -> {
                // Providers whose terms rule out unattended tests ([SpeedProvider.inScripts]).
                val offered = servers.filter { (step.kind != StepKind.UPLOAD || it.kind.uploads) && it.kind.provider?.inScripts != false }
                    .let { list -> step.server?.takeIf { s -> list.none { it.base == s.base && it.kind == s.kind } }?.let { list + it } ?: list }
                CardRows {
                    StackedRow(stringResource(R.string.script_server)) {
                        if (offered.isEmpty()) {
                            Text(stringResource(R.string.script_no_upload_servers), style = AppType.xs, color = colors.mutedForeground)
                        } else {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (server in offered) {
                                    val chosen = step.server?.let { it.base == server.base && it.kind == server.kind } == true
                                    ChoicePill(chosen, server.name, { save(step.copy(server = server)) })
                                }
                            }
                        }
                    }
                    if (step.kind != StepKind.SPEEDTEST) SecondsRow(step, ::save)
                    StreamsRow(step, ::save, STREAM_CHOICES)
                }
            }
            StepKind.HTTP_GET, StepKind.HTTP_POST, StepKind.FTP_DOWNLOAD, StepKind.FTP_UPLOAD -> UrlEditor(step, ::save)
            StepKind.PING -> CardRows {
                StackedRow(stringResource(R.string.script_host)) { HostField(step.host) { save(step.copy(host = it)) } }
                SettingsRow(stringResource(R.string.script_count), trailing = { NumberBox(step.count, 1..ScriptStep.MAX_PINGS, { save(step.copy(count = it)) }) })
                SettingsRow(stringResource(R.string.script_interval), trailing = { NumberBox(step.intervalMs, 200..60_000, { save(step.copy(intervalMs = it)) }) })
                SettingsRow(stringResource(R.string.script_size), trailing = { NumberBox(step.size, 0..65_000, { save(step.copy(size = it)) }) })
                SettingsRow(stringResource(R.string.script_timeout), trailing = { NumberBox(step.timeoutMs, 100..60_000, { save(step.copy(timeoutMs = it)) }) })
            }
            StepKind.IPERF -> IperfEditor(step, ::save)
            StepKind.ECHO -> EchoEditor(step, ::save)
            StepKind.CALL, StepKind.ANSWER -> CallEditor(step, rooted, ::save)
            StepKind.DATA -> CardRows {
                StackedRow(stringResource(R.string.script_kind_data)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ChoicePill(!step.on, stringResource(R.string.script_data_off), { save(step.copy(on = false)) })
                        ChoicePill(step.on, stringResource(R.string.script_data_on), { save(step.copy(on = true)) })
                    }
                }
            }
            StepKind.DATA_SIM -> CardRows {
                StackedRow(stringResource(R.string.script_kind_data_sim)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (slot in 0..1) ChoicePill(step.slot == slot, stringResource(R.string.script_sim_n, slot + 1), { save(step.copy(slot = slot)) })
                    }
                }
            }
            StepKind.WAIT, StepKind.AIRPLANE -> CardRows { SecondsRow(step, ::save) }
            StepKind.RESTART, StepKind.GROUP -> Unit
        }
        Spacer(Modifier.height(12.dp))
        CardRows { RepeatRows(step, ::save, together = index > 0 && !parentParallel) }
        // The new step is already saved; this button only navigates back.
        if (added) {
            Spacer(Modifier.height(16.dp))
            AppButton(stringResource(R.string.script_add), onBack, Modifier.fillMaxWidth(), kind = ButtonKind.PRIMARY, icon = R.drawable.ic_check)
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun SecondsRow(step: ScriptStep, save: (ScriptStep) -> Unit, title: Int = R.string.script_seconds) {
    SettingsRow(stringResource(title), trailing = { NumberBox(step.seconds, 1..ScriptStep.MAX_SECONDS, { save(step.copy(seconds = it)) }) })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StreamsRow(step: ScriptStep, save: (ScriptStep) -> Unit, choices: List<Int>, title: Int = R.string.script_streams) {
    StackedRow(stringResource(title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (count in choices) {
                val label = if (count == SpeedOptions.AUTO_STREAMS) stringResource(R.string.speed_option_streams_auto) else count.toString()
                ChoicePill(step.streams == count, label, { save(step.copy(streams = count)) })
            }
        }
    }
}

/** HTTP and FTP steps; seconds = 0 transfers each file once. */
@Composable
private fun UrlEditor(step: ScriptStep, save: (ScriptStep) -> Unit) {
    val ftp = step.kind == StepKind.FTP_DOWNLOAD || step.kind == StepKind.FTP_UPLOAD
    val hint = stringResource(if (ftp) R.string.script_url_hint_ftp else R.string.script_url_hint_http)
    val urls = step.urls.ifEmpty { listOf("") }
    fun setUrl(i: Int, value: String?) {
        val list = urls.toMutableList()
        if (value == null) list.removeAt(i) else list[i] = value.trim()
        save(step.copy(urls = list.ifEmpty { listOf("") }))
    }
    CardRows {
        StackedRow(stringResource(R.string.script_url)) { UrlField(urls[0], hint) { setUrl(0, it) } }
        StackedRow(stringResource(R.string.script_url_more)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (i in 1 until urls.size) UrlField(urls[i], hint, onRemove = { setUrl(i, null) }) { setUrl(i, it) }
                if (urls.size < ScriptStep.MAX_URLS) {
                    Text(
                        stringResource(R.string.script_url_add), style = AppType.smMedium, color = appColors.primary,
                        modifier = Modifier.pressable({ save(step.copy(urls = urls + "")) }, shape = RoundedCornerShape(6.dp)).padding(vertical = 4.dp, horizontal = 2.dp),
                    )
                }
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    CardRows {
        if (!step.kind.uploads) {
            SettingsRow(stringResource(R.string.script_whole_file), onClick = { save(step.copy(seconds = if (step.seconds == 0) 15 else 0)) }, switch = step.seconds == 0)
        }
        if (step.seconds > 0) SecondsRow(step, save)
        StreamsRow(step, save, SESSION_CHOICES, title = R.string.script_sessions)
        SettingsRow(stringResource(R.string.script_stall), trailing = {
            NumberBox(step.stall, 0..ScriptStep.MAX_STALL, { save(step.copy(stall = it)) }, placeholder = stringResource(R.string.script_none_short))
        })
    }
}

@Composable
private fun IperfEditor(step: ScriptStep, save: (ScriptStep) -> Unit) {
    CardRows {
        StackedRow(stringResource(R.string.script_version)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (version in listOf(3, 2)) {
                    ChoicePill(step.version == version, if (version == 3) "iPerf3" else "iPerf 2", {
                        val before = if (step.version == 2) Iperf2.DEFAULT_PORT else Iperf3.DEFAULT_PORT
                        val after = if (version == 2) Iperf2.DEFAULT_PORT else Iperf3.DEFAULT_PORT
                        save(step.copy(version = version, port = if (step.port == before) after else step.port))
                    })
                }
            }
        }
        StackedRow(stringResource(R.string.script_protocol)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoicePill(!step.udp, "TCP", { save(step.copy(udp = false)) })
                ChoicePill(step.udp, "UDP", { save(step.copy(udp = true)) })
            }
        }
        StackedRow(stringResource(R.string.script_host)) { HostField(step.host) { save(step.copy(host = it)) } }
        SettingsRow(stringResource(R.string.script_port), trailing = { NumberBox(step.port, 1..65535, { save(step.copy(port = it)) }) })
        if (step.version == 3) {
            StackedRow(stringResource(R.string.script_direction)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ChoicePill(step.reverse, stringResource(R.string.script_direction_down), { save(step.copy(reverse = true)) })
                    ChoicePill(!step.reverse, stringResource(R.string.script_direction_up), { save(step.copy(reverse = false)) })
                }
            }
        } else {
            // iPerf 2 (2.0.12) has no reverse: it only sends.
            SettingsRow(stringResource(R.string.script_direction), trailing = { Text(stringResource(R.string.script_direction_up), style = AppType.sm, color = appColors.mutedForeground) })
        }
        SecondsRow(step, save)
        SettingsRow(stringResource(R.string.script_streams), trailing = { NumberBox(step.streams, SpeedOptions.STREAMS_TYPED, { save(step.copy(streams = it)) }) })
        SettingsRow(stringResource(R.string.script_bitrate), trailing = {
            MbitBox(step.kbps, { save(step.copy(kbps = it)) }, placeholder = if (step.udp) "1" else stringResource(R.string.script_bitrate_none))
        })
        if (step.udp) SettingsRow(stringResource(R.string.script_datagram), trailing = { NumberBox(step.size, Iperf3.MIN_UDP_LENGTH..Iperf3.MAX_UDP_LENGTH, { save(step.copy(size = it)) }) })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EchoEditor(step: ScriptStep, save: (ScriptStep) -> Unit) {
    CardRows {
        StackedRow(stringResource(R.string.script_host)) { HostField(step.host) { save(step.copy(host = it)) } }
        StackedRow(stringResource(R.string.script_echo_service)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoicePill(step.port == EchoTest.ECHO_PORT, "Echo (7)", { save(step.copy(port = EchoTest.ECHO_PORT)) })
                ChoicePill(step.port == EchoTest.DISCARD_PORT, "Discard (9)", { save(step.copy(port = EchoTest.DISCARD_PORT)) })
            }
        }
        SettingsRow(stringResource(R.string.script_port), trailing = { NumberBox(step.port, 1..65535, { save(step.copy(port = it)) }) })
        StackedRow(stringResource(R.string.script_protocol)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoicePill(step.udp, "UDP", { save(step.copy(udp = true)) })
                ChoicePill(!step.udp, "TCP", { save(step.copy(udp = false)) })
            }
        }
        SettingsRow(stringResource(R.string.script_bitrate), trailing = { MbitBox(step.kbps, { save(step.copy(kbps = it)) }, placeholder = "0,5") })
        SecondsRow(step, save)
        if (step.udp) SettingsRow(stringResource(R.string.script_datagram), trailing = { NumberBox(step.size, Iperf3.MIN_UDP_LENGTH..Iperf3.MAX_UDP_LENGTH, { save(step.copy(size = it)) }) })
    }
}

@Composable
private fun CallEditor(step: ScriptStep, rooted: Boolean, save: (ScriptStep) -> Unit) {
    val colors = appColors
    val outgoing = step.kind == StepKind.CALL
    CardRows {
        if (outgoing) {
            StackedRow(stringResource(R.string.script_number)) {
                AppTextField(
                    step.number, { save(step.copy(number = it)) }, stringResource(R.string.script_number_hint), Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), textStyle = AppType.sm,
                )
            }
        }
        StackedRow(stringResource(R.string.script_sim)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoicePill(step.slot < 0, stringResource(if (outgoing) R.string.script_sim_default else R.string.script_sim_any), { save(step.copy(slot = -1)) })
                for (slot in 0..1) ChoicePill(step.slot == slot, stringResource(R.string.script_sim_n, slot + 1), { save(step.copy(slot = slot)) })
            }
        }
        SettingsRow(stringResource(if (outgoing) R.string.script_setup_call else R.string.script_setup_answer), trailing = {
            NumberBox(step.setup, 1..ScriptStep.MAX_SETUP, { save(step.copy(setup = it)) })
        })
        SettingsRow(stringResource(R.string.script_talk), trailing = {
            if (outgoing) {
                NumberBox(step.seconds, 1..ScriptStep.MAX_SECONDS, { save(step.copy(seconds = it)) })
            } else {
                NumberBox(step.seconds, 0..ScriptStep.MAX_SECONDS, { save(step.copy(seconds = it)) }, placeholder = stringResource(R.string.script_talk_until), width = 120.dp)
            }
        })
    }
    if (!rooted) Text(stringResource(R.string.script_calls_root_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp))
}

@Composable
private fun HostField(value: String, onChange: (String) -> Unit) {
    AppTextField(
        value, { onChange(it.trim().take(253)) }, stringResource(R.string.script_host_hint), Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), textStyle = AppType.sm,
    )
}

@Composable
private fun UrlField(value: String, hint: String, onRemove: (() -> Unit)? = null, onChange: (String) -> Unit) {
    val trailing: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = if (onRemove == null) {
        null
    } else {
        {
            Box(Modifier.size(28.dp).pressable(onRemove, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_close, tint = appColors.mutedForeground, size = 14.dp, description = stringResource(R.string.script_delete))
            }
        }
    }
    AppTextField(
        value, { onChange(it.take(ScriptStep.MAX_URL)) }, hint, Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), textStyle = AppType.sm,
        trailing = trailing,
    )
}

/**
 * Integer field that applies a typed value as soon as it is within [range], and shows the current value again on blur.
 * With a [placeholder], empty means 0.
 */
@Composable
private fun NumberBox(value: Int, range: IntRange, onValue: (Int) -> Unit, placeholder: String? = null, width: Dp = 92.dp) {
    fun shown(number: Int) = if (number == 0 && placeholder != null) "" else number.toString()
    var text by remember { mutableStateOf(shown(value)) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(value) { if (!focused) text = shown(value) }
    AppTextField(
        text,
        { typed ->
            text = typed.filter(Char::isDigit).take(7)
            val number = if (text.isEmpty() && placeholder != null) 0 else text.toIntOrNull()
            if (number != null && number in range && number != value) onValue(number)
        },
        placeholder.orEmpty(),
        Modifier.width(width).onFocusChanged { focus ->
            focused = focus.isFocused
            if (!focus.isFocused) text = shown(value)
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        textStyle = AppType.sm.copy(textAlign = TextAlign.End, fontFeatureSettings = "tnum"),
    )
}

/** Mbit/s input (point or comma as separator) stored as kbit/s; empty is 0. */
@Composable
private fun MbitBox(kbps: Int, onValue: (Int) -> Unit, placeholder: String) {
    fun shown(value: Int) = if (value == 0) "" else NumberFormat.getNumberInstance().apply { maximumFractionDigits = 3; isGroupingUsed = false }.format(value / 1000.0)
    var text by remember { mutableStateOf(shown(kbps)) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(kbps) { if (!focused) text = shown(kbps) }
    AppTextField(
        text,
        { typed ->
            text = typed.filter { it.isDigit() || it == '.' || it == ',' }.take(9)
            val value = if (text.isEmpty()) 0 else text.replace(',', '.').toDoubleOrNull()?.let { Math.round(it * 1000).toInt() }
            if (value != null && value in 0..ScriptStep.MAX_KBPS && value != kbps) onValue(value)
        },
        placeholder,
        Modifier.width(150.dp).onFocusChanged { focus ->
            focused = focus.isFocused
            if (!focus.isFocused) text = shown(kbps)
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        textStyle = AppType.sm.copy(textAlign = TextAlign.End, fontFeatureSettings = "tnum"),
    )
}

// ───────────────────────────── A past run ─────────────────────────────

@Composable
private fun ColumnScope.RunPage(services: EfiraApp.Services, run: ScriptRun, unit: SpeedUnit, bottom: Dp, onBack: () -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    BackRow(run.script, onBack) {
        TitleIcon(R.drawable.ic_share, stringResource(R.string.script_share)) { share(context, run) }
        TitleIcon(R.drawable.ic_delete, stringResource(R.string.script_delete)) {
            services.scripts.deleteRun(run.startedAt)
            onBack()
        }
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = bottom)) {
        Spacer(Modifier.height(10.dp))
        CardRows {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(endText(run.end, run.detail), style = AppType.smMedium, color = if (run.end == RunEnd.FAILED) colors.destructive else colors.foreground)
                Text(runLine(run), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground)
            }
        }
        val steps = summary(run.results)
        if (steps.size > 1 || steps.any { it.total > 1 }) {
            Group(stringResource(R.string.script_summary))
            CardRows { for (line in steps) SummaryRow(line, unit) }
        }
        Group(stringResource(R.string.script_runs_group))
        CardRows {
            // Only the latest results; a run keeps up to 500.
            for (result in inOrder(run.results.takeLast(SHOWN_RESULTS))) ResultRow(result, unit, showRound = run.rounds > 1, fullCell = true)
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** One step's results over a run: successes out of total, and means over the successful ones. */
private class StepSummary(
    val path: List<Int>,
    val kind: StepKind,
    val target: String?,
    val total: Int,
    val ok: Int,
    val bps: Double?,
    val pingMs: Double?,
    val setupMs: Double?,
    val lossPercent: Double?,
)

private fun summary(results: List<StepResult>): List<StepSummary> =
    results.groupBy { pathLabel(it.path) }.values.map { list ->
        val good = list.filter { it.error == null }
        fun mean(values: List<Double>) = values.takeIf { it.isNotEmpty() }?.average()
        StepSummary(
            list.first().path, list.first().kind, list.first().target, list.size, good.size,
            bps = mean(good.mapNotNull { it.bps }), pingMs = mean(good.mapNotNull { it.pingMs }),
            setupMs = mean(good.mapNotNull { it.setupMs?.toDouble() }), lossPercent = mean(good.mapNotNull { it.lossPercent }),
        )
    }.sortedWith { a, b -> Scripts.comparePaths(a.path, b.path) }

@Composable
private fun SummaryRow(line: StepSummary, unit: SpeedUnit) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${pathLabel(line.path)} ${kindName(line.kind)}" + (line.target?.let { " · $it" } ?: ""), style = AppType.sm, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val parts = listOfNotNull(
                stringResource(R.string.script_summary_ok, line.ok, line.total),
                line.lossPercent?.let { stringResource(R.string.script_loss, oneDecimal(it)) },
                line.setupMs?.takeIf { line.kind.call || line.kind.url }?.let { stringResource(if (line.kind.call) R.string.script_setup_value else R.string.script_first_byte, oneDecimal(it / 1000.0, 2)) },
            )
            Text(parts.joinToString(" · "), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = if (line.ok < line.total) colors.amber else colors.mutedForeground, maxLines = 1)
        }
        val figure = when {
            line.bps != null -> "${speedText(line.bps, unit)} ${unitText(unit)}"
            line.pingMs != null -> "${msText(line.pingMs)} ${stringResource(R.string.speed_ms)}"
            line.setupMs != null && line.kind.call -> "${oneDecimal(line.setupMs / 1000.0, 2)} ${stringResource(R.string.speed_seconds_unit)}"
            else -> null
        }
        if (figure != null) {
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = 8.dp)) {
                Text(figure, style = AppType.smMedium.copy(fontFeatureSettings = "tnum"), color = colors.foreground, maxLines = 1)
                Text(stringResource(R.string.script_mean), style = AppType.xs, color = colors.mutedForeground)
            }
        }
    }
}

/** Shares a run's results as CSV, one line per step result with its cell. */
private fun share(context: Context, run: ScriptRun) {
    val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    fun d(value: Double?, digits: Int = 2) = value?.let { String.format(Locale.US, "%.${digits}f", it) }.orEmpty()
    val csv = buildString {
        appendLine("round,step,repeat,kind,target,start,duration_s,dl_mbps,ul_mbps,back_mbps,bytes,ping_ms,jitter_ms,min_ms,max_ms,sent,received,out_of_order,setup_s,alert_s,talk_s,data_back_s,rat,band,arfcn,pci,enb,cell,rsrp,sinr,error")
        for (r in inOrder(run.results)) {
            val cell = r.cell
            listOf(
                r.round, pathLabel(r.path), r.repeat, r.kind.key, r.target.orEmpty().replace(",", " "), stamp.format(Date(r.startedAt)), d(r.durationMs / 1000.0, 1),
                d(r.bps?.div(1e6)), d(r.upBps?.div(1e6)), d(r.backBps?.div(1e6)), r.bytes, d(r.pingMs), d(r.jitterMs), d(r.minMs), d(r.maxMs),
                r.sent ?: "", r.received ?: "", r.outOfOrder ?: "", d(r.setupMs?.div(1000.0), 3), d(r.alertMs?.div(1000.0), 3), d(r.talkMs?.div(1000.0), 1),
                d(r.backMs?.div(1000.0), 1), cell?.rat?.name.orEmpty(), cell?.band.orEmpty(), cell?.arfcn ?: "", cell?.pci ?: "", cell?.enb ?: "", cell?.localCell ?: "",
                d(cell?.rsrp, 1), d(cell?.sinr, 1), r.error.orEmpty().replace(",", " ").replace("\n", " "),
            ).joinTo(this, ",")
            appendLine()
        }
    }
    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, "${run.script} ${stamp.format(Date(run.startedAt))}")
        .putExtra(Intent.EXTRA_TEXT, csv)
    context.startActivity(Intent.createChooser(send, run.script).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

// ───────────────────────────── The bar ─────────────────────────────

/** Draws no glass of its own, like [SpeedTestBar]. */
@Composable
internal fun ScriptBar(
    services: EfiraApp.Services,
    onExpand: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = appColors
    val scripts = services.scripts
    val state by scripts.state.collectAsStateWithLifecycle()
    val list by scripts.scripts.collectAsStateWithLifecycle()
    val selected by scripts.selected.collectAsStateWithLifecycle()
    val unit = services.speedTests.options.collectAsStateWithLifecycle().value.unit
    val start = rememberStart(services)
    var picking by remember { mutableStateOf(false) }
    val running = state.running
    // The running (or just finished) script, else the selected one.
    val script = state.script ?: list.firstOrNull { it.id == selected } ?: list.firstOrNull()
    val active = state.active.firstOrNull { !it.waiting } ?: state.active.firstOrNull()
    val right by services.settings.barButtonRight.state.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth().padding(start = if (right) 6.dp else 8.dp, end = if (right) 8.dp else 6.dp, top = 8.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val canRun = running || (script != null && script.leafCount > 0)
            val button = @Composable {
                Box(
                    Modifier
                        .size(44.dp)
                        .padding(2.dp)
                        .then(if (running) Modifier.border(1.dp, colors.border, CircleShape) else Modifier.background(colors.primary.copy(alpha = if (canRun) 1f else 0.35f), CircleShape))
                        .pressable({ if (running) scripts.stop() else if (script != null && script.leafCount > 0) start(script.id) else onExpand() }, shape = CircleShape, pressedScale = 0.9f),
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(
                        if (running) R.drawable.ic_stop_circle else R.drawable.ic_play,
                        tint = if (running) colors.foreground else colors.onPrimary,
                        size = 20.dp,
                        description = stringResource(if (running) R.string.script_stop else R.string.script_run),
                    )
                }
            }
            if (!right) button()
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Row(
                    Modifier.then(if (!running && list.isNotEmpty()) Modifier.pressable({ picking = true }, shape = RoundedCornerShape(6.dp), pressedScale = 0.98f) else Modifier),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (running && active != null) {
                        Text("${active.key}. ${kindName(active.kind)}", style = AppType.xsSemibold, color = colors.primary, maxLines = 1)
                    }
                    val name = when {
                        running && active != null -> activeLine(active).ifEmpty { null }
                        else -> script?.name ?: stringResource(R.string.script_none)
                    }
                    if (name != null) {
                        Text(
                            (if (running && active != null) "· " else "") + name,
                            style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    if (!running && list.isNotEmpty()) AppIcon(R.drawable.ic_arrow_down, tint = colors.mutedForeground, size = 12.dp)
                }
                val (figure, figureUnit) = when {
                    running && active != null -> activeFigure(active, unit)
                    running -> "…" to ""
                    else -> state.results.lastOrNull { it.error == null && (it.bps != null || it.pingMs != null) }?.let { last ->
                        if (last.bps != null) speedText(last.bps!!, unit) to unitText(unit) else msText(last.pingMs!!) to stringResource(R.string.speed_ms)
                    } ?: ("—" to "")
                }
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(figure, style = AppType.xl.copy(fontFeatureSettings = "tnum"), color = colors.foreground, maxLines = 1)
                    if (figureUnit.isNotEmpty()) Text(figureUnit, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(bottom = 3.dp))
                }
            }
            BarIcon(R.drawable.ic_chevron_up, stringResource(R.string.speed_expand), onExpand)
            if (!running) BarIcon(R.drawable.ic_close, stringResource(R.string.action_close), onClose)
            if (right) button()
        }
        val line = when {
            state.script != null -> runningLine(state, null)
            script != null -> scriptLine(script)
            else -> null
        }
        if (line != null) {
            Row(
                Modifier.padding(start = if (right) 10.dp else 0.dp, end = if (right) 0.dp else 8.dp, top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val clock = @Composable { UnderButton(right) { if (state.script != null) RunClock(running, state.startedAt, state.endedAt, System::currentTimeMillis) } }
                if (!right) clock()
                Text(line, style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (right) clock()
            }
        }
        state.end?.takeIf { !running }?.let { end ->
            Text(
                endText(end, state.detail), style = AppType.xs,
                color = when (end) {
                    RunEnd.FAILED -> colors.destructive
                    RunEnd.LIMIT -> colors.amber
                    else -> colors.mutedForeground
                },
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = if (right) Modifier.padding(start = 10.dp, end = 54.dp, top = 4.dp) else Modifier.padding(start = 54.dp, end = 8.dp, top = 4.dp),
            )
        }
        if (running) ProgressLine(
            active?.progress ?: 0f, if (active?.waiting == true) colors.mutedForeground else colors.primary, colors.foreground.copy(alpha = 0.08f),
            Modifier.padding(start = if (right) 8.dp else 10.dp, end = if (right) 10.dp else 8.dp, top = 10.dp),
        )
    }
    ScriptPicker(picking, { picking = false }, list, script?.id) { id ->
        scripts.select(id)
        scripts.dismiss()
        picking = false
    }
}

@Composable
internal fun scriptTint(services: EfiraApp.Services): Color {
    val up by remember(services) { services.scripts.state.map(::movesUp).distinctUntilChanged() }
        .collectAsStateWithLifecycle(movesUp(services.scripts.state.value))
    return when (up) {
        null -> Color.Transparent
        true -> SpeedUpColor
        false -> SpeedDownColor
    }
}

/** Whether the active step uploads (true) or downloads (false); null for neither. */
private fun movesUp(state: ScriptState): Boolean? {
    val step = state.active.firstOrNull { !it.waiting }?.takeIf { state.running } ?: return null
    return when {
        step.phase == Phase.UPLOAD || step.phase == null && step.kind.uploads -> true
        step.phase == Phase.DOWNLOAD -> false
        step.phase == null && (step.kind == StepKind.DOWNLOAD || step.kind == StepKind.HTTP_GET || step.kind == StepKind.FTP_DOWNLOAD) -> false
        else -> null
    }
}

@Composable
private fun BarIcon(icon: Int, description: String, onClick: () -> Unit) {
    Box(Modifier.size(36.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = appColors.mutedForeground, size = 18.dp, description = description)
    }
}

@Composable
private fun ScriptPicker(visible: Boolean, onDismiss: () -> Unit, list: List<Script>, selected: String?, onPick: (String) -> Unit) {
    val colors = appColors
    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        Text(stringResource(R.string.script_title), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp))
        Hairline(colors.border)
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (script in list) {
                val chosen = script.id == selected
                Row(
                    Modifier.fillMaxWidth()
                        .pressable({ onPick(script.id) }, shape = RoundedCornerShape(10.dp), pressedScale = 0.99f)
                        .then(if (chosen) Modifier.background(colors.primary.copy(alpha = if (colors.isDark) 0.16f else 0.08f), RoundedCornerShape(10.dp)) else Modifier)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(script.name, style = RowTitleStyle, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(scriptLine(script), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (chosen) AppIcon(R.drawable.ic_check, tint = colors.primary, size = 18.dp)
                }
            }
        }
    }
}

// ───────────────────────────── Texts ─────────────────────────────

@Composable
internal fun kindName(kind: StepKind): String = stringResource(
    when (kind) {
        StepKind.DOWNLOAD -> R.string.script_kind_download
        StepKind.UPLOAD -> R.string.script_kind_upload
        StepKind.SPEEDTEST -> R.string.script_kind_speedtest
        StepKind.HTTP_GET -> R.string.script_kind_http_get
        StepKind.HTTP_POST -> R.string.script_kind_http_post
        StepKind.FTP_DOWNLOAD -> R.string.script_kind_ftp_download
        StepKind.FTP_UPLOAD -> R.string.script_kind_ftp_upload
        StepKind.PING -> R.string.script_kind_ping
        StepKind.IPERF -> R.string.script_kind_iperf
        StepKind.ECHO -> R.string.script_kind_echo
        StepKind.CALL -> R.string.script_kind_call
        StepKind.ANSWER -> R.string.script_kind_answer
        StepKind.WAIT -> R.string.script_kind_wait
        StepKind.DATA -> R.string.script_kind_data
        StepKind.DATA_SIM -> R.string.script_kind_data_sim
        StepKind.AIRPLANE -> R.string.script_kind_airplane
        StepKind.RESTART -> R.string.script_kind_restart
        StepKind.GROUP -> R.string.script_kind_group
    },
)

internal fun kindIcon(kind: StepKind): Int = when (kind) {
    StepKind.DOWNLOAD -> R.drawable.ic_download
    StepKind.UPLOAD -> R.drawable.ic_upload
    StepKind.SPEEDTEST -> R.drawable.ic_speed
    StepKind.HTTP_GET, StepKind.HTTP_POST -> R.drawable.ic_globe
    StepKind.FTP_DOWNLOAD, StepKind.FTP_UPLOAD -> R.drawable.ic_folder
    StepKind.PING -> R.drawable.ic_wave_square
    StepKind.IPERF -> R.drawable.ic_server_stack
    StepKind.ECHO -> R.drawable.ic_swap_vertical
    StepKind.CALL, StepKind.ANSWER -> R.drawable.ic_phone
    StepKind.WAIT -> R.drawable.ic_hourglass
    StepKind.DATA -> R.drawable.ic_cellular
    StepKind.DATA_SIM -> R.drawable.ic_sim
    StepKind.AIRPLANE -> R.drawable.ic_airplane
    StepKind.RESTART -> R.drawable.ic_refresh
    StepKind.GROUP -> R.drawable.ic_layers
}

@Composable
private fun phaseName(phase: Phase): String? = when (phase) {
    Phase.PING -> stringResource(R.string.speed_phase_ping)
    Phase.DOWNLOAD -> stringResource(R.string.speed_phase_download)
    Phase.UPLOAD -> stringResource(R.string.speed_phase_upload)
    else -> null
}

@Composable
private fun callPhaseName(phase: CallPhase): String = stringResource(
    when (phase) {
        CallPhase.DIALING -> R.string.script_call_dialing
        CallPhase.ALERTING -> R.string.script_call_alerting
        CallPhase.WAITING -> R.string.script_call_waiting
        CallPhase.RINGING -> R.string.script_call_ringing
        CallPhase.ACTIVE -> R.string.script_call_active
    },
)

@Composable
internal fun stepLine(step: ScriptStep): String {
    val s = stringResource(R.string.speed_seconds_unit)
    val auto = stringResource(R.string.speed_option_streams_auto).lowercase()
    val streams = if (step.streams == SpeedOptions.AUTO_STREAMS) auto else "${step.streams}×"
    val mbit = stringResource(R.string.script_mbit)
    val parts = when (step.kind) {
        StepKind.DOWNLOAD, StepKind.UPLOAD -> listOfNotNull(step.server?.name, "${step.seconds} $s", streams)
        StepKind.SPEEDTEST -> listOfNotNull(step.server?.name, streams)
        StepKind.HTTP_GET, StepKind.HTTP_POST, StepKind.FTP_DOWNLOAD, StepKind.FTP_UPLOAD -> listOf(
            Scripts.urlTarget(step.urls) ?: "—",
            if (step.seconds == 0) stringResource(R.string.script_whole_file).lowercase() else "${step.seconds} $s",
            streams,
        )
        StepKind.PING -> listOf(step.host.ifBlank { "—" }, "×${step.count}", "${step.intervalMs} ${stringResource(R.string.speed_ms)}")
        StepKind.IPERF -> listOfNotNull(
            (if (step.version == 2) "v2 " else "") + step.host.ifBlank { "—" } + if (step.port != (if (step.version == 2) Iperf2.DEFAULT_PORT else Iperf3.DEFAULT_PORT)) ":${step.port}" else "",
            if (step.udp) "UDP" else null,
            if (step.version == 2 || !step.reverse) "↑" else "↓", "${step.seconds} $s", "-P ${step.streams}",
            if (step.kbps > 0) "${oneDecimal(step.kbps / 1000.0, 3)} $mbit" else null,
        )
        StepKind.ECHO -> listOf(step.host.ifBlank { "—" } + ":${step.port}", if (step.udp) "UDP" else "TCP", "${oneDecimal(step.kbps / 1000.0, 3)} $mbit", "${step.seconds} $s")
        StepKind.CALL -> listOf(step.number.ifBlank { "—" }, "${step.seconds} $s") + listOfNotNull(if (step.slot >= 0) stringResource(R.string.script_sim_n, step.slot + 1) else null)
        StepKind.ANSWER -> listOfNotNull(if (step.slot >= 0) stringResource(R.string.script_sim_n, step.slot + 1) else null, if (step.seconds > 0) "${step.seconds} $s" else null)
        StepKind.DATA -> listOf(stringResource(if (step.on) R.string.script_data_on else R.string.script_data_off).lowercase())
        StepKind.DATA_SIM -> listOf(stringResource(R.string.script_sim_n, step.slot + 1))
        StepKind.WAIT, StepKind.AIRPLANE -> listOf("${step.seconds} $s")
        StepKind.RESTART -> emptyList()
        StepKind.GROUP -> listOfNotNull(
            pluralStringResource(R.plurals.script_steps_count, step.steps.size, step.steps.size),
            if (step.parallel) stringResource(R.string.script_parallel).lowercase() else null,
        )
    }
    return (parts + listOfNotNull(
        if (step.repeat > 1) "×${step.repeat}" else null,
        if (step.pause > 0) "+${step.pause} $s" else null,
    )).joinToString(" · ").trim()
}

@Composable
internal fun scriptLine(script: Script): String = listOfNotNull(
    pluralStringResource(R.plurals.script_steps_count, script.leafCount, script.leafCount),
    when (script.repeat) {
        0 -> "∞"
        1 -> null
        else -> "×${script.repeat}"
    },
    if (script.limitMb > 0) bytesText(script.limitMb * 1_000_000L) else null,
).joinToString(" · ")

@Composable
private fun runLine(run: ScriptRun): String = listOfNotNull(
    SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(run.startedAt)),
    clock(run.endedAt - run.startedAt),
    bytesText(run.bytes),
    when (run.end) {
        RunEnd.DONE -> null
        else -> endText(run.end, null)
    },
).joinToString(" · ")

@Composable
private fun endText(end: RunEnd, detail: String?): String = when (end) {
    RunEnd.DONE -> stringResource(R.string.script_end_done)
    RunEnd.STOPPED -> stringResource(R.string.script_end_stopped)
    RunEnd.LIMIT -> stringResource(R.string.script_end_limit)
    RunEnd.FAILED -> stringResource(R.string.script_end_failed, detail.orEmpty())
}

@Composable
private fun resultFigure(result: StepResult, unit: SpeedUnit): String {
    if (result.error != null) return "—"
    val s = stringResource(R.string.speed_seconds_unit)
    return when {
        result.bps != null -> speedText(result.bps, unit) + (result.upBps?.let { " / ${speedText(it, unit)}" } ?: "") + " ${unitText(unit)}"
        result.kind.call && result.setupMs != null -> "${oneDecimal(result.setupMs / 1000.0, 2)} $s"
        result.kind.call && result.talkMs != null -> clock(result.talkMs)
        result.pingMs != null -> "${msText(result.pingMs)} ${stringResource(R.string.speed_ms)}"
        result.backMs != null -> stringResource(R.string.script_data_back, oneDecimal(result.backMs / 1000.0))
        else -> clock(result.durationMs)
    }
}

@Composable
private fun resultDetail(result: StepResult, unit: SpeedUnit, cell: Boolean): String {
    val ms = stringResource(R.string.speed_ms)
    val parts = ArrayList<String>()
    when {
        result.kind == StepKind.PING -> {
            if (result.minMs != null && result.maxMs != null) parts += "${msText(result.minMs)}–${msText(result.maxMs)} $ms"
            result.jitterMs?.let { parts += "${stringResource(R.string.speed_jitter).lowercase()} ${msText(it)} $ms" }
            result.lossPercent?.let { parts += stringResource(R.string.script_loss, oneDecimal(it)) }
        }
        result.kind.call -> {
            result.alertMs?.let { parts += stringResource(R.string.script_alert, oneDecimal(it / 1000.0, 2)) }
            if (result.setupMs != null) result.talkMs?.let { parts += stringResource(R.string.script_talk_done, clock(it)) }
        }
        else -> {
            result.backBps?.let { parts += stringResource(R.string.script_back_speed, "${speedText(it, unit)} ${unitText(unit)}") }
            if (result.pingMs != null && result.bps != null) parts += "${stringResource(R.string.speed_ping).lowercase()} ${msText(result.pingMs)} $ms"
            // Only iPerf and echo report the transfer's jitter; for other kinds jitterMs is the loaded ping's.
            result.jitterMs?.takeIf { result.kind == StepKind.IPERF || result.kind == StepKind.ECHO }?.let { parts += "${stringResource(R.string.speed_jitter).lowercase()} ${msText(it)} $ms" }
            result.lossPercent?.let { parts += stringResource(R.string.script_loss, oneDecimal(it)) }
            result.outOfOrder?.takeIf { it > 0 }?.let { parts += stringResource(R.string.script_out_of_order, it) }
            if (result.kind.url) result.setupMs?.let { parts += stringResource(R.string.script_first_byte, oneDecimal(it / 1000.0, 2)) }
        }
    }
    if (result.bytes >= StepResult.SHOWN_BYTES) parts += bytesText(result.bytes)
    if (cell) result.cell?.let { parts += cellTitle(it) }
    return parts.joinToString(" · ")
}

private fun oneDecimal(value: Double, digits: Int = 1): String = NumberFormat.getNumberInstance().apply { maximumFractionDigits = digits; minimumFractionDigits = 0 }.format(value)


/** Bytes as MB or GB, decimal (as operators count). */
@Composable
internal fun bytesText(bytes: Long): String {
    val format = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }
    return if (bytes >= 1_000_000_000L) stringResource(R.string.script_gigabytes, format.format(bytes / 1e9)) else stringResource(R.string.speed_megabytes, format.format(bytes / 1e6))
}

/** Formats as m:ss, or h:mm:ss from an hour. */
internal fun clock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

/** Results in script order: by round, step path and repeat (parallel steps finish in any order). */
private fun inOrder(results: List<StepResult>): List<StepResult> =
    results.sortedWith { a, b ->
        if (a.round != b.round) a.round.compareTo(b.round) else Scripts.comparePaths(a.path, b.path).takeIf { it != 0 } ?: a.repeat.compareTo(b.repeat)
    }

private val STREAM_CHOICES = listOf(SpeedOptions.AUTO_STREAMS, 1, 2, 4, 8, 16, 32)
private val SESSION_CHOICES = listOf(SpeedOptions.AUTO_STREAMS, 1, 2, 4, 8, 16, 32)
private const val RECENT = 3
private const val DONE_SHOWN = 12
private const val SHOWN_RESULTS = 200

/** Fold time of a deleted script's row; from its own page it first waits [FOLD_AFTER_BACK_MS] for the list. */
private const val ROW_FOLD_MS = 250
private const val FOLD_AFTER_BACK_MS = 300
