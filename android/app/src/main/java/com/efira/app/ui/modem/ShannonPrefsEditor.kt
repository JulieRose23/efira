package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.SearchWords
import com.efira.app.modem.qc.ActiveLimit
import com.efira.app.modem.sec.ShannonCombos
import com.efira.app.modem.sec.UeCapMapping
import com.efira.app.modem.sec.UeCapPrefs
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.pressable
import com.efira.app.ui.filters.FoldArrow
import com.efira.app.ui.filters.Reveal
import com.efira.app.ui.filters.ToggleChip
import com.efira.app.ui.settings.CardRows
import com.efira.app.ui.settings.DescriptionStyle
import com.efira.app.ui.settings.Group
import com.efira.app.ui.settings.ROW_GAP
import com.efira.app.ui.settings.ROW_PADDING
import com.efira.app.ui.settings.RowTitleStyle
import com.efira.app.ui.settings.SelectField
import com.efira.app.ui.settings.SelectOption
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Data preferences for a Pixel's Shannon modem (root with a module system: Magisk, KernelSU). Edits the combination
 * files the modem builds its capability from (modem/sec/UeCapPrefs) and optionally `ap_plmn_mapping.binarypb`
 * (modem/sec/UeCapMapping), mounted by the app's root module (modem/sec/UeCapModule). Applying restarts the modem,
 * shared_modem_platform first (ModemMonitor.restartModem): about ten seconds without service on both SIMs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShannonPrefsEditor(modem: ModemMonitor, slot: Int, bottom: Dp) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<ModemMonitor.ShannonPrefs?>(null) }
    var pending by remember { mutableStateOf(emptyMap<UeCapPrefs.Pref, Boolean>()) }
    var pendingLimits by remember { mutableStateOf<List<UeCapPrefs.BandLimit>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var readError by remember { mutableStateOf<String?>(null) }
    var without by remember { mutableStateOf<ShannonCombos.Failure.Kind?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var askedAt by remember { mutableStateOf<Long?>(null) }
    var askedHere by remember { mutableStateOf(false) }
    var limits by remember { mutableStateOf<List<ActiveLimit>>(emptyList()) }
    val status by modem.restart.collectAsStateWithLifecycle()
    val running = status?.running == true

    suspend fun reload() {
        val read = runCatching { modem.shannonPrefs() }
        val failure = read.exceptionOrNull()
        without = (failure as? ShannonCombos.Failure)?.kind?.takeIf { it == ShannonCombos.Failure.Kind.SERIES_FILES || it == ShannonCombos.Failure.Kind.NO_FILES }
        readError = failure?.takeIf { without == null }?.let { modemFailure(context, it) }
        read.getOrNull()?.let { state = it }
    }
    LaunchedEffect(Unit) {
        busy = true
        reload()
        busy = false
    }
    LaunchedEffect(Unit) {
        limits = runCatching { modem.shannonLimits() }.getOrDefault(emptyList())
    }
    fun restartModem() {
        askedAt = System.currentTimeMillis()
        askedHere = true
        modem.startRestart(slot)
    }
    LaunchedEffect(status) {
        val ended = status?.takeIf { !it.running } ?: return@LaunchedEffect
        val asked = askedAt ?: return@LaunchedEffect
        if (ended.startedAt < asked) return@LaunchedEffect
        askedAt = null
        busy = true
        for (attempt in 0 until TAKEN_TRIES) {
            reload()
            if (ended.error != null || state?.waiting != true) break
            delay(TAKEN_STEP_MS)
        }
        limits = runCatching { modem.shannonLimits() }.getOrDefault(limits)
        busy = false
    }
    fun apply(
        off: Map<String, Set<UeCapPrefs.Pref>>,
        bandLimits: Map<String, List<UeCapPrefs.BandLimit>>,
    ) {
        if ((off.isEmpty() && bandLimits.isEmpty()) || busy || running) return
        busy = true
        error = null
        askedHere = false
        scope.launch {
            val failure = runCatching { modem.shannonPrefsApply(off, bandLimits) }.exceptionOrNull()
            if (failure == null) {
                pending = emptyMap()
                pendingLimits = null
                restartModem()
            } else {
                error = modemFailure(context, failure)
            }
            reload()
            busy = false
        }
    }
    fun applyProfile(profile: UeCapMapping.Profile?, allNetworks: Boolean, simPlmns: List<String>) {
        if (busy || running) return
        busy = true
        error = null
        askedHere = false
        scope.launch {
            val failure = runCatching { modem.shannonProfileApply(profile, allNetworks, simPlmns) }.exceptionOrNull()
            if (failure == null) {
                restartModem()
            } else {
                error = modemFailure(context, failure)
            }
            reload()
            limits = runCatching { modem.shannonLimits() }.getOrDefault(limits)
            busy = false
        }
    }

    val now = state
    if (now == null) {
        Column(Modifier.fillMaxSize().padding(bottom = bottom)) {
            readError?.let { Problem(it) }
            val said = when {
                busy -> R.string.modem_forcing_reading
                without == ShannonCombos.Failure.Kind.SERIES_FILES -> R.string.shannon_prefs_series
                without == ShannonCombos.Failure.Kind.NO_FILES -> R.string.shannon_prefs_no_files
                else -> R.string.modem_forcing_unread
            }
            androidx.compose.animation.Crossfade(said, animationSpec = tween(SAID_MS), label = "prefs-said") { text ->
                Text(stringResource(text), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(16.dp))
            }
        }
        return
    }
    val fileOf = now.files.flatMap { file -> file.available.map { it to file } }.toMap()
    val rows = UeCapPrefs.Pref.entries.filter { it in fileOf }
    val nrFile = now.files.firstOrNull { !it.lte }
    fun held(pref: UeCapPrefs.Pref) = pref !in fileOf.getValue(pref).off
    val owners = now.files.flatMap { it.owners }.distinct()
    val disabled = now.files.flatMap { it.disabled }.distinct()
    val globalDlOff = nrFile != null && (pending[UeCapPrefs.Pref.NR_DL_MIMO] == false || (UeCapPrefs.Pref.NR_DL_MIMO !in pending && UeCapPrefs.Pref.NR_DL_MIMO in nrFile.off))
    val globalUlOff = nrFile != null && (pending[UeCapPrefs.Pref.NR_UL_MIMO] == false || (UeCapPrefs.Pref.NR_UL_MIMO !in pending && UeCapPrefs.Pref.NR_UL_MIMO in nrFile.off))
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
            Text(stringResource(R.string.shannon_prefs_note, now.files.joinToString(", ") { it.name }), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp))
            Said(!now.modules, stringResource(R.string.shannon_prefs_no_modules), colors.destructive)
            Said(now.modules && now.unmounted, stringResource(R.string.shannon_prefs_no_metamodule), colors.amber)
            Said(now.modules && owners.isNotEmpty(), stringResource(R.string.shannon_prefs_owner, owners.joinToString(", ")), colors.amber)
            Said(disabled.isNotEmpty(), stringResource(R.string.shannon_prefs_disabled, disabled.joinToString(", ")), colors.amber)
            Said(now.waiting && !running, stringResource(R.string.shannon_prefs_waiting), colors.amber)
            if (rows.isEmpty() && nrFile == null) {
                Text(stringResource(R.string.shannon_prefs_none), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp))
            } else {
                val grouped = rows.groupBy { it.lte }.toList().sortedBy { !it.first }
                for ((lte, group) in grouped) {
                    Group(if (lte) "LTE" else "NR")
                    CardRows {
                        for (pref in group) {
                            val on = pending[pref] ?: held(pref)
                            val how = if (pref == UeCapPrefs.Pref.LTE_DL_MIMO_CA) R.string.shannon_prefs_how_ca_only else null
                            OnOffRow(pref.title, how, on, changed = pref in pending, enabled = !busy && !running && now.modules) { wanted ->
                                pending = if (wanted == held(pref)) pending - pref else pending + (pref to wanted)
                            }
                        }
                        if (!lte && nrFile != null) {
                            NrBandLimitsRow(
                                rows = pendingLimits ?: nrFile.bandLimits,
                                availableBands = nrFile.nrBands,
                                globalDlOff = globalDlOff,
                                globalUlOff = globalUlOff,
                                changed = pendingLimits != null,
                                enabled = !busy && !running && now.modules,
                            ) { next ->
                                pendingLimits = next.takeUnless { it == nrFile.bandLimits }
                            }
                        }
                    }
                }
                if (nrFile != null && grouped.none { !it.first }) {
                    Group("NR")
                    CardRows {
                        NrBandLimitsRow(
                            rows = pendingLimits ?: nrFile.bandLimits,
                            availableBands = nrFile.nrBands,
                            globalDlOff = globalDlOff,
                            globalUlOff = globalUlOff,
                            changed = pendingLimits != null,
                            enabled = !busy && !running && now.modules,
                        ) { next ->
                            pendingLimits = next.takeUnless { it == nrFile.bandLimits }
                        }
                    }
                }
            }
            now.profileState?.let { profileState ->
                ProfileCard(
                    state = profileState,
                    enabled = !busy && !running && now.modules,
                    onApply = { profile, allNetworks -> applyProfile(profile, allNetworks, profileState.simPlmns) },
                    onRestore = { applyProfile(null, false, emptyList()) },
                )
            }
            Reveal(limits.isNotEmpty()) {
                Column(Modifier.fillMaxWidth()) {
                    ActiveLimitsSection(
                        limits = limits,
                        titleRes = R.string.shannon_active_limits_title,
                        hintRes = R.string.shannon_active_limits_hint,
                    )
                }
            }
        }
        val nextLimits = nrFile?.let { file -> (pendingLimits ?: file.bandLimits).filter { it.active } }
        val offMap = now.files.associate { file -> file.name to rows.filter { fileOf[it] == file && !(pending[it] ?: held(it)) }.toSet() }
        val limitMap = now.files.associate { file -> file.name to if (file == nrFile) nextLimits.orEmpty() else file.bandLimits }
        val dirtyFiles = now.files.filter { file ->
            offMap[file.name] != file.off || limitMap[file.name] != file.bandLimits
        }
        val changed = pending.isNotEmpty() || pendingLimits != null
        Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = bottom)) {
            (error ?: readError)?.let { Problem(it) }
            if (askedHere) RestartStatusLine(status)
            Said(changed, stringResource(R.string.shannon_prefs_apply_note), colors.mutedForeground, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val anyChanged = now.files.filter { it.off.isNotEmpty() || it.bandLimits.isNotEmpty() }
                if (anyChanged.isNotEmpty()) {
                    AppButton(
                        stringResource(R.string.modem_radio_undo),
                        { apply(anyChanged.associate { it.name to emptySet() }, anyChanged.associate { it.name to emptyList() }) },
                        kind = ButtonKind.OUTLINE, height = 36.dp, enabled = !busy && !running,
                    )
                }
                if (now.waiting && !changed) {
                    AppButton(
                        stringResource(if (running) R.string.modem_restart_waiting else R.string.modem_radio_restart), ::restartModem,
                        kind = ButtonKind.OUTLINE, height = 36.dp, enabled = !busy && !running, loading = running,
                    )
                }
                AppButton(
                    stringResource(R.string.modem_forcing_apply),
                    {
                        val names = dirtyFiles.map { it.name }.toSet()
                        apply(offMap.filterKeys { it in names }, limitMap.filterKeys { it in names })
                    },
                    height = 36.dp, enabled = !busy && !running && changed && now.modules, loading = busy || running,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NrBandLimitsRow(
    rows: List<UeCapPrefs.BandLimit>,
    availableBands: List<Int>,
    globalDlOff: Boolean,
    globalUlOff: Boolean,
    changed: Boolean,
    enabled: Boolean,
    onChange: (List<UeCapPrefs.BandLimit>) -> Unit,
) {
    val colors = appColors
    var open by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    val summary = if (rows.isEmpty()) {
        stringResource(R.string.modem_radio_default)
    } else {
        val listed = rows.take(3).joinToString(", ") { "n${it.band}" } + if (rows.size > 3) "…" else ""
        pluralStringResource(R.plurals.modem_nr_mimo_bands_count, rows.size, rows.size, listed)
    }
    val autoLabel = stringResource(R.string.modem_nr_mimo_layer_default)
    val dlOptions = remember(autoLabel) { listOf(SelectOption(0, autoLabel), SelectOption(2, "2L")) }
    val ulOptions = remember(autoLabel) { listOf(SelectOption(0, autoLabel), SelectOption(1, "1L")) }
    val bwOptions = remember(autoLabel) { listOf(0, 20, 40, 50, 80).map { SelectOption(it, if (it == 0) autoLabel else "$it") } }
    val compactWidth = with(LocalDensity.current) { COMPACT_ROOM + AppType.sm.fontSize.toDp() * COMPACT_EMS }
    fun addBand(band: Int) {
        if (band !in 1..512 || rows.any { it.band == band }) return
        onChange((rows + UeCapPrefs.BandLimit(band, dlMimo = 2)).sortedBy { it.band })
        draft = ""
    }
    Column(Modifier.fillMaxWidth().animateContentSize(tween(SAID_MS))) {
        Row(
            Modifier.fillMaxWidth()
                .pressable({ open = !open }, shape = RectangleShape, pressedScale = 1f)
                .padding(horizontal = 16.dp, vertical = ROW_PADDING),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ROW_GAP),
        ) {
            Column(Modifier.weight(1f)) {
                val ink by animateColorAsState(if (changed) colors.amber else colors.foreground, tween(SAID_MS), label = "shannon-band-changed")
                Text(stringResource(R.string.shannon_band_limits_title), style = RowTitleStyle, color = ink)
                Text(summary, style = DescriptionStyle, color = colors.mutedForeground, modifier = Modifier.padding(top = 1.dp))
            }
            FoldArrow(open, colors.mutedForeground)
        }
        Reveal(open) {
            Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.shannon_band_limits_hint), style = DescriptionStyle, color = colors.mutedForeground)
                if (globalDlOff || globalUlOff) {
                    Text(stringResource(R.string.shannon_band_limits_global_note), style = DescriptionStyle, color = colors.amber)
                }
                for (row in rows) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("n${row.band}", style = AppType.smMedium, color = colors.foreground, modifier = Modifier.width(44.dp))
                            Text(stringResource(R.string.modem_nr_mimo_dl), style = AppType.xs, color = colors.mutedForeground)
                            SelectField(row.dlMimo, dlOptions, { v ->
                                val next = row.copy(dlMimo = v)
                                onChange(if (!next.active) rows.filterNot { it.band == row.band } else rows.map { if (it.band == row.band) next else it })
                            }, Modifier.width(compactWidth), enabled)
                            Text(stringResource(R.string.modem_nr_mimo_ul), style = AppType.xs, color = colors.mutedForeground)
                            SelectField(row.ulMimo, ulOptions, { v ->
                                val next = row.copy(ulMimo = v)
                                onChange(if (!next.active) rows.filterNot { it.band == row.band } else rows.map { if (it.band == row.band) next else it })
                            }, Modifier.width(compactWidth), enabled)
                            Spacer(Modifier.weight(1f))
                            Row(
                                Modifier.size(30.dp)
                                    .pressable({ onChange(rows.filterNot { it.band == row.band }) }, enabled = enabled, shape = RoundedCornerShape(8.dp), pressedScale = 0.92f),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.modem_nr_mimo_remove, row.band))
                            }
                        }
                        Row(Modifier.fillMaxWidth().padding(start = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.shannon_band_limits_bw), style = AppType.xs, color = colors.mutedForeground)
                            SelectField(row.maxBw, bwOptions, { v ->
                                val next = row.copy(maxBw = v)
                                onChange(if (!next.active) rows.filterNot { it.band == row.band } else rows.map { if (it.band == row.band) next else it })
                            }, Modifier.width(compactWidth), enabled)
                        }
                    }
                }
                val parsed = draft.trim().removePrefix("n").removePrefix("N").toIntOrNull()
                val canAdd = enabled && parsed != null && parsed in 1..512 && rows.none { it.band == parsed }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppTextField(
                        draft, { draft = it.filter(Char::isDigit).take(3) }, stringResource(R.string.modem_nr_mimo_band_hint),
                        Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
                        enabled = enabled, textStyle = AppType.sm,
                    )
                    AppButton(stringResource(R.string.modem_nr_mimo_add), { parsed?.let(::addBand) }, kind = ButtonKind.OUTLINE, height = 38.dp, enabled = canAdd)
                }
                val quick = availableBands.filter { b -> rows.none { it.band == b } }
                if (quick.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (band in quick) {
                            ToggleChip(false, "n$band", { if (enabled) addBand(band) })
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileCard(
    state: ModemMonitor.ShannonProfileState,
    enabled: Boolean,
    onApply: (UeCapMapping.Profile, Boolean) -> Unit,
    onRestore: () -> Unit,
) {
    val colors = appColors
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var selected by remember(state.activeCarrier, state.profiles) {
        mutableStateOf(state.profiles.firstOrNull { it.name == state.activeCarrier } ?: state.profiles.firstOrNull())
    }
    var allNetworks by remember(state.simPlmns) { mutableStateOf(state.simPlmns.isEmpty()) }
    Group(stringResource(R.string.shannon_profile_group))
    CardRows {
        Column(Modifier.fillMaxWidth().animateContentSize(tween(SAID_MS))) {
            Row(
                Modifier.fillMaxWidth()
                    .pressable({ open = !open }, shape = RectangleShape, pressedScale = 1f)
                    .padding(horizontal = 16.dp, vertical = ROW_PADDING),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ROW_GAP),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.shannon_profile_title), style = RowTitleStyle, color = colors.foreground)
                    val subtitle = buildString {
                        append(state.activeCarrier ?: "–")
                        when {
                            state.ownedByUs -> append(" · " + stringResource(R.string.shannon_profile_by_app))
                            state.owners.isNotEmpty() -> append(" · " + state.owners.joinToString(", "))
                        }
                    }
                    Text(subtitle, style = DescriptionStyle, color = colors.mutedForeground, modifier = Modifier.padding(top = 1.dp))
                }
                FoldArrow(open, colors.mutedForeground)
            }
            Reveal(open) {
                Column(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.shannon_profile_hint), style = DescriptionStyle, color = colors.mutedForeground)
                    Text(stringResource(R.string.shannon_profile_warn), style = DescriptionStyle, color = colors.amber)
                    if (state.simPlmns.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            ToggleChip(!allNetworks, state.simPlmns.joinToString(", "), { if (enabled) allNetworks = false })
                            ToggleChip(allNetworks, stringResource(R.string.shannon_profile_all_networks), {
                                if (enabled) {
                                    allNetworks = true
                                    state.profiles.firstOrNull { it.name == "PLATFORM" }?.let { selected = it }
                                }
                            })
                        }
                    }
                    AppTextField(
                        query, { query = it }, stringResource(R.string.shannon_profile_search),
                        Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                        enabled = enabled, textStyle = AppType.sm,
                    )
                    val filtered = remember(state.profiles, query) {
                        val q = query.trim()
                        if (q.isEmpty()) state.profiles.take(MAX_PROFILE_CHIPS)
                        else state.profiles.filter { SearchWords.inAny(q, it.name) }.take(MAX_PROFILE_CHIPS)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (profile in filtered) {
                            val label = if (profile.name == "PLATFORM") "PLATFORM" else "${profile.name} (#${profile.confId})"
                            ToggleChip(selected?.name == profile.name, label, {
                                if (!enabled) return@ToggleChip
                                selected = profile
                                if (profile.name != "PLATFORM" && state.simPlmns.isNotEmpty()) allNetworks = false
                            })
                        }
                    }
                    if (state.owners.isNotEmpty() && !state.ownedByUs) {
                        Text(stringResource(R.string.shannon_profile_owner, state.owners.joinToString(", ")), style = DescriptionStyle, color = colors.amber)
                    }
                    if (state.disabled.isNotEmpty()) {
                        Text(stringResource(R.string.shannon_profile_disabled, state.disabled.joinToString(", ")), style = DescriptionStyle, color = colors.amber)
                    }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.ownedByUs) {
                            AppButton(stringResource(R.string.shannon_profile_restore), onRestore, kind = ButtonKind.OUTLINE, height = 34.dp, enabled = enabled)
                        }
                        AppButton(
                            stringResource(R.string.shannon_profile_apply),
                            { selected?.let { onApply(it, allNetworks) } },
                            height = 34.dp,
                            enabled = enabled && selected != null && (selected?.name == "PLATFORM" || state.simPlmns.isNotEmpty()),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Said(shown: Boolean, text: String, color: Color, modifier: Modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp)) {
    val last = remember { arrayOfNulls<String>(1) }
    if (shown) last[0] = text
    AnimatedVisibility(
        shown,
        enter = fadeIn(tween(SAID_MS)) + expandVertically(tween(SAID_MS)),
        exit = fadeOut(tween(SAID_MS)) + shrinkVertically(tween(SAID_MS)),
    ) {
        Text(last[0] ?: text, style = AppType.xs, color = color, modifier = modifier)
    }
}

private const val SAID_MS = 220
private const val MAX_PROFILE_CHIPS = 24
private val COMPACT_ROOM = 38.dp
private const val COMPACT_EMS = 2.8f

/** Wait for the modem to request the file after a restart: 8 reads 2 s apart. */
private const val TAKEN_TRIES = 8
private const val TAKEN_STEP_MS = 2_000L
