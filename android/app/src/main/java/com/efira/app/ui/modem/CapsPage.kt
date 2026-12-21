package com.efira.app.ui.modem

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.PaddingValues
import com.efira.app.modem.SourceKind
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.togetherWith
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.qc.CaCombo
import com.efira.app.modem.qc.CaComboSet
import com.efira.app.modem.qc.ComboQuery
import com.efira.app.modem.qc.ComboRate
import com.efira.app.modem.qc.ComboSort
import com.efira.app.modem.qc.RootFailure
import com.efira.app.ui.components.AppTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import com.efira.app.modem.qc.ModemDetails
import com.efira.app.modem.sec.ShannonCombos
import com.efira.app.modem.sec.ShannonNv
import androidx.compose.runtime.LaunchedEffect
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.filters.FoldArrow
import com.efira.app.ui.filters.Reveal
import com.efira.app.ui.filters.TickBox
import com.efira.app.ui.filters.ToggleChip
import androidx.compose.foundation.shape.RoundedCornerShape
import com.efira.app.modem.qc.BandPick
import com.efira.app.modem.qc.RepeatPick
import com.efira.app.ui.settings.CardNote
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The room the floating bar takes at the bottom: lists scroll under the bar and pad their ends by this much. */
internal val LocalCapsBottom = androidx.compose.runtime.staticCompositionLocalOf { 0.dp }

private enum class CapsPart { MODEM, CA, SIM, MBN, EFS, NV }

@Composable
private fun PartSwitch(part: CapsPart, modifier: Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.(CapsPart) -> Unit) {
    val shift = with(LocalDensity.current) { 28.dp.roundToPx() }
    androidx.compose.animation.AnimatedContent(
        part, modifier,
        transitionSpec = {
            val side = if (targetState.ordinal > initialState.ordinal) 1 else -1
            (
                androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220, delayMillis = 50)) +
                    androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(280, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { side * shift }
                ) togetherWith (
                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120)) +
                    androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(200)) { -side * shift / 2 }
                )
        },
        label = "caps-part",
    ) { shown -> Column(Modifier.fillMaxSize()) { content(shown) } }
}

@Composable
private fun EditorSwitch(open: Boolean, content: @Composable androidx.compose.foundation.layout.ColumnScope.(Boolean) -> Unit) {
    val ease = androidx.compose.animation.core.FastOutSlowInEasing
    androidx.compose.animation.AnimatedContent(
        open, Modifier.fillMaxSize(),
        transitionSpec = {
            if (targetState) {
                (androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(320, easing = ease)) { it / 4 } +
                    androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220, delayMillis = 40))) togetherWith
                    (androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(320, easing = ease)) { -it / 12 } +
                        androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)))
            } else {
                (androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(320, easing = ease)) { -it / 12 } +
                    androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220, delayMillis = 40))) togetherWith
                    (androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(280, easing = ease)) { it / 4 } +
                        androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180)))
            }
        },
        label = "caps-editor",
    ) { shown -> Column(Modifier.fillMaxSize()) { content(shown) } }
}

internal enum class ComboKind { LTE, ENDC, NRCA, NRDC }

/**
 * Qualcomm (root): combinations are caught whenever the modem logs them while building its capabilities
 * (modem/qc/CaCombos). Refresh re-attaches the SIM so the modem logs them now, and repeats while a long list is
 * missing lost packets. Only EFS (once its lock is open, CapsEfs) and an MBN switch (CapsMbn) write to the modem; only
 * the re-attach and an MBN switch affect the network.
 *
 * Pixel Shannon (root): combinations come from the modem's .binarypb files (modem/sec/ShannonCombos) and are edited
 * through the root module (CapsUeCapEdit); NV writes keep the old values (CapsShannonNv). Nothing here is per SIM, but
 * where the files can't give this phone's lists — none at all (Exynos 5123), or files of the whole phone series (Exynos
 * 5300): there CA shows the SIM's last UE Capability Information (CapsSent).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CapsPage(services: com.efira.app.EfiraApp.Services, sim: ResolvedSim?, sims: List<ResolvedSim>, picked: Int, onSim: (Int) -> Unit, source: SourceKind?, bottom: Dp) {
    val colors = appColors
    val modem = services.modem
    val shannon = source == SourceKind.SHANNON
    // MediaTek: the helper's modem log and AT channel status, and the SIM cards, read by AT command (the other SIM's
    // with the channel turned to its side).
    val mediatek = source == SourceKind.MEDIATEK
    // Root reads Qualcomm logs and services or Shannon files; without root, Shizuku (shell user) reads only the SIM.
    val shell = source == SourceKind.SHIZUKU && sim != null
    val visible = (source == SourceKind.QUALCOMM && sim != null) || shannon || mediatek || shell
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val all by modem.combos.collectAsStateWithLifecycle()
    val slot = sim?.sim?.slot
    // Shannon: the lists read from its files when the page opens, and the LTE file picked among candidates, if any.
    var files by remember { mutableStateOf<ShannonCombos.Result?>(null) }
    var lteChoice by rememberSaveable { mutableStateOf<String?>(null) }
    var noLog by remember { mutableStateOf(false) }
    // No combination files on this phone at all, or only those of its whole series ([seriesFiles]): reading again
    // won't change that. CA then shows the SIM's last UE Capability Information (SentCombos), which is per SIM.
    var noFiles by remember { mutableStateOf(false) }
    var seriesFiles by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf<SentCapability?>(null) }
    // Without files of its own: LTE CA the modem keeps in NV, from its carrier configuration (Exynos 5123, 5300).
    var modemLte by remember(slot) { mutableStateOf<com.efira.app.modem.sec.ModemLteCa?>(null) }
    // Series files: EN-DC and NR CA of this phone's hardware variant, once its last answer confirms the variant.
    var variant by remember { mutableStateOf<VariantCombos?>(null) }
    var sentShare by remember { mutableStateOf<Pair<SentCapability, Pair<com.efira.app.modem.qc.CaComboSet, ComboSource>>?>(null) }
    val set = if (shannon) files?.set else slot?.let { all[it] }
    var part by rememberSaveable { mutableStateOf(CapsPart.MODEM) }
    var shannonPart by rememberSaveable { mutableStateOf(CapsPart.MODEM) }
    // Editing the combination files through the root module (CapsUeCapEdit).
    var editing by remember { mutableStateOf(false) }
    // Bumped by the title bar's refresh to reread Shannon's modem part.
    var modemRefresh by remember { mutableStateOf(0) }
    var fishing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // The share sheet and the list it shares, as filtered (reported by ComboTabs).
    var sharing by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf<ComboShown?>(null) }
    // Modem, IMS and SIM details, read when the page opens or another SIM is picked.
    var details by remember { mutableStateOf<ModemDetails?>(null) }
    var reading by remember { mutableStateOf(false) }
    var readError by remember { mutableStateOf<String?>(null) }
    // Shannon's combination files, read apart from the SIM's details.
    var readingFiles by remember { mutableStateOf(false) }
    var filesError by remember { mutableStateOf<String?>(null) }

    fun read() {
        if (slot == null || reading) return
        reading = true
        readError = null
        scope.launch {
            try {
                details = modem.details(slot)
            } catch (failure: Exception) {
                readError = failure.message ?: failure.javaClass.simpleName
            }
            reading = false
        }
    }
    fun readFiles(choice: String? = lteChoice) {
        if (readingFiles) return
        readingFiles = true
        filesError = null
        scope.launch {
            try {
                val read = modem.shannonCombos(choice)
                files = read
                noLog = false
                seriesFiles = read.series != null
                noFiles = seriesFiles
            } catch (failure: ShannonCombos.Failure) {
                noLog = failure.kind == ShannonCombos.Failure.Kind.NO_LOG
                seriesFiles = failure.kind == ShannonCombos.Failure.Kind.SERIES_FILES
                noFiles = failure.kind == ShannonCombos.Failure.Kind.NO_FILES || seriesFiles
                if (!noLog && !noFiles) filesError = failure.message ?: failure.kind.name
            } catch (failure: Exception) {
                filesError = failure.message ?: failure.javaClass.simpleName
            }
            readingFiles = false
        }
    }
    // Shannon: SIM is the one part read per SIM; NV only on a Pixel.
    val shannonShown = when {
        shannonPart == CapsPart.NV && !ShannonNv.pixel -> CapsPart.CA
        shannonPart == CapsPart.SIM && sims.isEmpty() -> CapsPart.MODEM
        else -> shannonPart
    }
    var simAsked by remember { mutableStateOf(0) }
    var detailsSlot by remember { mutableStateOf<Int?>(null) }
    // Reads of the SIM part, counted ([0] the latest, [1] 1 while one holds [reading]): a read left running when another
    // SIM is picked or the part is left can't be stopped midway, so it ends without touching the page.
    val simRun = remember { intArrayOf(0, 0) }
    // Shannon's and MediaTek's SIM part: read when the part opens, another SIM is picked or the header asks.
    val simShown = visible && ((shannon && shannonShown == CapsPart.SIM) || (mediatek && part == CapsPart.SIM))
    LaunchedEffect(simShown, slot, simAsked) {
        val run = ++simRun[0]
        if (simRun[1] == 1) {
            reading = false
            simRun[1] = 0
        }
        if (!simShown || slot == null) return@LaunchedEffect
        if (detailsSlot != slot) details = null
        reading = true
        simRun[1] = 1
        readError = null
        try {
            details = modem.details(slot)
            detailsSlot = slot
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            readError = failure.message ?: failure.javaClass.simpleName
        } finally {
            if (simRun[0] == run) {
                reading = false
                simRun[1] = 0
            }
        }
    }
    // Shannon files aren't per SIM, so a SIM change doesn't reread them.
    LaunchedEffect(visible, slot.takeUnless { shannon }) {
        if (visible && shannon) {
            readFiles()
        } else if (visible && slot != null && !mediatek) {
            details = null
            read()
        }
    }

    fun fish() {
        if (slot == null || fishing) return
        fishing = true
        error = null
        val since = System.currentTimeMillis()
        scope.launch {
            val failure = modem.reattach(slot)
            if (failure != null) {
                fishing = false
                error = context.getString(R.string.modem_caps_refresh_failed, failure)
                return@launch
            }
            // The modem logs its lists on detach and again on attach; they arrive with the helper's next round.
            var came = withTimeoutOrNull(WAIT_MS) { modem.combos.first { (it[slot]?.at ?: 0L) >= since - EARLY_MS } }
            // The NR lists come with the LTE one if the network asks for NR capabilities. Without NR on air the modem
            // logs them only when NR is toggled off and on, the second step here.
            if (modem.hasNr(slot) != false) {
                val nr = withTimeoutOrNull(NR_WAIT_MS) { modem.combos.first { (it[slot]?.nrAt ?: 0L) >= since - EARLY_MS } }
                if (nr == null && modem.nrCycle(slot) == null) {
                    came = withTimeoutOrNull(NR_CYCLE_WAIT_MS) { modem.combos.first { (it[slot]?.nrAt ?: 0L) >= since - EARLY_MS } } ?: came
                }
                // A flagship's lists span hundreds of packets and some get lost on the way. Toggling NR makes the modem
                // log them again, the copies fill each other's gaps, and a round that brings nothing new ends it.
                for (round in 0 until FILL_ROUNDS) {
                    settled(modem, slot)
                    val short = modem.combos.value[slot]?.takeIf { it.partial.isNotEmpty() } ?: break
                    if (modem.nrCycle(slot) != null) break
                    withTimeoutOrNull(NR_CYCLE_WAIT_MS) { modem.combos.first { (it[slot]?.nrAt ?: 0L) > short.nrAt } } ?: break
                    settled(modem, slot)
                    if ((modem.combos.value[slot]?.partial?.sumOf { it.missing } ?: 0) >= short.partial.sumOf { it.missing }) break
                }
            }
            fishing = false
            if (came == null) error = context.getString(R.string.modem_caps_none_came)
        }
    }

    // The EFS lock closes whenever its part is left; so does the NVRAM lock (MediaTek).
    val efsLock = remember { EfsLock() }
    val efsPlace = remember { EfsPlace() }
    val nvramLock = remember { EfsLock() }
    LaunchedEffect(visible, part) {
        if (!visible || part != CapsPart.EFS) {
            efsLock.open = false
            efsLock.asking = false
        }
        if (!visible || part != CapsPart.NV) {
            nvramLock.open = false
            nvramLock.asking = false
        }
    }
    // Series files: a new answer may come with a new log of the modem's, so the files are read again.
    LaunchedEffect(sent?.message) { if (shannon && files?.series != null && sent != null) readFiles() }
    // The modem's own LTE CA, once it is known to have no files of this phone's; again after the SIM registers anew,
    // when the modem may have loaded another carrier's configuration.
    LaunchedEffect(shannon && noFiles, slot, sent?.message) {
        if (!shannon || !noFiles) return@LaunchedEffect
        modemLte = runCatching { modem.shannonModemLte(slot ?: 0) }.getOrNull()
    }
    // Combinations from a UE Capability Information are shared as Signaling shares them: with where they went; those of
    // the phone's variant ([variant]) as the files' are.
    val sentMode = shannon && noFiles
    val viaVariant = variant.takeIf { sentMode }
    val app = stringResource(R.string.app_name)
    LaunchedEffect(sharing, sent) {
        val now = sent
        if (!sharing || !sentMode || viaVariant != null || now == null || slot == null || sentShare?.first === now) return@LaunchedEffect
        val session = modem.session.value
        sentShare = now to kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            capabilityShare(context, app, now.message, now.overview, session?.let { capabilityOrigin(it, slot, now.message.at) }, modem.decoder::capabilityContainers)
        }
    }
    val sentShared = sentShare?.takeIf { it.first === sent }?.second
    // With the modem's own LTE CA, the lists go as files' do: its confseqs, and EN-DC and NR CA from the answer.
    val own = modemLte.takeIf { sentMode && viaVariant == null }
    val ownSet = own?.let { lte ->
        com.efira.app.modem.qc.CaComboSet(lte.combos, sent?.overview?.endc, sent?.overview?.nrca, null, null, emptySet(), sent?.message?.at ?: lte.at, emptyList(), files = lte.files.map { it.first })
    }
    val fromSent = sentMode && viaVariant == null && own == null
    ComboShareSheet(
        if (fromSent) sharing && sentShared != null else sharing, { sharing = false },
        when { viaVariant != null -> viaVariant.set; ownSet != null -> ownSet; fromSent -> sentShared?.first; else -> set }, shown,
        when {
            own != null -> own.files
            viaVariant?.modemLte != null -> files?.sources.orEmpty() + viaVariant.modemLte.files
            fromSent -> emptyList()
            else -> files?.takeIf { shannon }?.sources.orEmpty()
        },
        if (fromSent) sentShared?.second else null,
    )
    androidx.activity.compose.BackHandler(shannon && editing && shannonShown == CapsPart.CA) { editing = false }
    CompositionLocalProvider(LocalCapsBottom provides bottom) {
    Column(Modifier.fillMaxSize()) {
        // On Shannon only the SIM part is per SIM, and CA where it comes from the SIM's UE Capability Information: the
        // switch shows there alone.
        val perSim = !shannon || shannonShown == CapsPart.SIM || (shannonShown == CapsPart.CA && sentMode)
        val line = listOf(sourceTitle(source), simLine(sim.takeIf { perSim })).filter { it.isNotEmpty() }.joinToString(" · ")
        ModemTitleBar(AnnotatedString(stringResource(R.string.nav_modem_info)), line, sims, picked, onSim, simSwitch = perSim, leading = {
            if (fishing || reading || readingFiles) Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Spinner(colors.mutedForeground) }
            if (mediatek && part == CapsPart.SIM) HeaderIcon(R.drawable.ic_refresh, stringResource(R.string.modem_caps_reread)) { if (!reading) simAsked++ }
            if (visible && mediatek && part == CapsPart.NV) EfsLockButton(nvramLock)
            if (visible && !mediatek) {
                if (shannon) {
                    if (shannonShown == CapsPart.CA && (if (sentMode) sent != null || modemLte != null else set != null && !set.empty)) HeaderIcon(R.drawable.ic_share, stringResource(R.string.modem_caps_share)) { sharing = true }
                    if (shannonShown == CapsPart.CA && files != null && files?.series == null && !editing) HeaderIcon(R.drawable.ic_edit, stringResource(R.string.uecap_edit)) { editing = true }
                    // Without files there is nothing to reread: the lists follow the session by themselves.
                    if (shannonShown == CapsPart.CA && !sentMode) HeaderIcon(R.drawable.ic_refresh, stringResource(R.string.modem_caps_reread)) { readFiles() }
                    if (shannonShown == CapsPart.MODEM) HeaderIcon(R.drawable.ic_refresh, stringResource(R.string.modem_caps_reread)) { modemRefresh++ }
                    if (shannonShown == CapsPart.SIM && !reading) HeaderIcon(R.drawable.ic_refresh, stringResource(R.string.modem_caps_reread)) { simAsked++ }
                } else when {
                    part == CapsPart.CA -> {
                        // Shareable also when only unknown log layouts came, for their raw bytes.
                        if (set != null && (!set.empty || set.unknown.isNotEmpty())) HeaderIcon(R.drawable.ic_share, stringResource(R.string.modem_caps_share)) { sharing = true }
                        if (set != null && !set.empty) {
                            HeaderIcon(R.drawable.ic_refresh, stringResource(R.string.modem_caps_refresh), colors.mutedForeground.takeIf { fishing || slot == null }) { fish() }
                        }
                    }
                    part == CapsPart.MODEM || part == CapsPart.SIM -> HeaderIcon(R.drawable.ic_refresh, stringResource(R.string.modem_caps_reread)) { read() }
                    part == CapsPart.EFS -> EfsLockButton(efsLock)
                    else -> Unit
                }
            }
        })
        Column(Modifier.weight(1f).then(LocalSimFade.current?.content ?: Modifier)) {
            if (!visible) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = bottom)) {
                    // The baseband version is public to any app. Some phones list one per modem
                    // ("g5400c-…,g5400c-…"); duplicates are shown once.
                    if (source == SourceKind.ANDROID) android.os.Build.getRadioVersion()?.split(',')?.map(String::trim)?.filter(String::isNotEmpty)?.distinct()?.joinToString(", ")?.ifEmpty { null }?.let { version ->
                        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                            Text("Baseband", style = AppType.smMedium, color = colors.foreground, modifier = Modifier.width(104.dp))
                            Text(version, style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f))
                        }
                    }
                    SourceChecksList(services, source, sim?.sim?.slot, bottom)
                }
            } else if (mediatek) {
                val mediatekPart = when (part) {
                    CapsPart.SIM, CapsPart.NV -> part
                    else -> CapsPart.MODEM
                }
                Segmented(
                    listOf(Segment(CapsPart.MODEM, stringResource(R.string.modem_caps_modem)), Segment(CapsPart.SIM, "SIM"), Segment(CapsPart.NV, "NVRAM")),
                    mediatekPart, { part = it }, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                )
                Hairline(colors.border)
                PartSwitch(mediatekPart, Modifier.weight(1f)) { shownPart ->
                if (shownPart == CapsPart.SIM) {
                    val simScroll = rememberScrollState()
                    Column(Modifier.weight(1f).verticalScroll(simScroll).padding(bottom = LocalCapsBottom.current)) {
                        readError?.let { Problem(stringResource(R.string.modem_caps_read_failed, it)) }
                        SimPart(details?.sim, reading, simScroll)
                    }
                } else if (shownPart == CapsPart.NV) {
                    Column(Modifier.weight(1f)) { MediatekNvramPart(modem, visible, nvramLock) }
                } else {
                    Column(Modifier.weight(1f)) { MediatekModemPart(modem) }
                }
                }
            } else if (shell) {
                Hairline(colors.border)
                val simScroll = rememberScrollState()
                Column(Modifier.weight(1f).verticalScroll(simScroll).padding(bottom = LocalCapsBottom.current)) {
                    readError?.let { Problem(stringResource(R.string.modem_caps_read_failed, it)) }
                    SimPart(details?.sim, reading, simScroll)
                }
            } else {
                // Shannon gets MODEM, CA, SIM (telephony's file command) and NV: MBN and EFS need Qualcomm services.
                if (shannon) {
                    Segmented(
                        // NV only on Pixels: it uses Pixel firmware commands that Samsung's Exynos modems lack.
                        listOf(Segment(CapsPart.MODEM, stringResource(R.string.modem_caps_modem)), Segment(CapsPart.CA, "CA")) +
                            (if (sims.isNotEmpty()) listOf(Segment(CapsPart.SIM, "SIM")) else emptyList()) +
                            if (ShannonNv.pixel) listOf(Segment(CapsPart.NV, "NV")) else emptyList(),
                        shannonShown, { shannonPart = it }, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                    )
                } else {
                    Segmented(
                        listOf(
                            Segment(CapsPart.MODEM, stringResource(R.string.modem_caps_modem)), Segment(CapsPart.CA, "CA"),
                            Segment(CapsPart.SIM, "SIM"), Segment(CapsPart.MBN, "MBN"), Segment(CapsPart.EFS, "EFS"),
                        ),
                        part, { part = it }, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                    )
                }
                Hairline(colors.border)
                PartSwitch(if (shannon) shannonShown else part, Modifier.weight(1f)) { shownPart ->
                    when (shownPart) {
                        CapsPart.NV -> ShannonNvPart(modem, visible)
                        CapsPart.MODEM -> if (shannon) ShannonModemPart(modem, visible, modemRefresh) else Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
                            readError?.let { Problem(stringResource(R.string.modem_caps_read_failed, it)) }
                            ModemPart(details, reading, set, modem.hardwareBands) { efsPlace.open(com.efira.app.modem.qc.RfFrontEnds.REPORT); part = CapsPart.EFS }
                        }
                        CapsPart.SIM -> {
                            val simScroll = rememberScrollState()
                            Column(Modifier.weight(1f, fill = false).verticalScroll(simScroll).padding(bottom = LocalCapsBottom.current)) {
                                readError?.let { Problem(stringResource(R.string.modem_caps_read_failed, it)) }
                                SimPart(details?.sim, reading, simScroll)
                            }
                        }
                        CapsPart.MBN -> MbnPart(modem, visible, slot)
                        CapsPart.EFS -> EfsBrowser(modem, visible, slot ?: 0, efsLock, efsPlace)
                        CapsPart.CA -> EditorSwitch(shannon && editing && files != null) { editorShown ->
                        if (editorShown) {
                            files?.let { read -> UeCapEditor(modem, read, { editing = false }) { readFiles() } }
                        } else {
                            error?.let { Problem(it) }
                            if (shannon) filesError?.let { Problem(stringResource(R.string.modem_caps_read_failed, it)) }
                            if (fishing) Text(stringResource(R.string.modem_caps_waiting), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                            if (shannon && (set == null || set.empty)) {
                                // No files of this phone: the combinations come from the SIM's UE Capability Information.
                                androidx.compose.animation.AnimatedContent(
                                    noFiles, Modifier.weight(1f, fill = false),
                                    transitionSpec = {
                                        androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220, delayMillis = 40)) togetherWith
                                            androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(150))
                                    },
                                    label = "shannonNoFiles",
                                ) { without ->
                                    if (without) {
                                        Column(Modifier.fillMaxSize()) { SentCombos(modem, slot, seriesFiles, files?.series, modemLte, { sent = it }, { variant = it }) { shown = it } }
                                    } else {
                                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
                                            Spacer(Modifier.height(8.dp))
                                            val note = when {
                                                noLog -> R.string.modem_caps_shannon_none
                                                readingFiles -> R.string.modem_caps_shannon_reading
                                                else -> null
                                            }
                                            androidx.compose.animation.AnimatedContent(
                                                note,
                                                transitionSpec = {
                                                    androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220, delayMillis = 40)) togetherWith
                                                        androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(150))
                                                },
                                                label = "shannonFilesNote",
                                            ) { shown ->
                                                when (shown) {
                                                    null -> Spacer(Modifier.fillMaxWidth())
                                                    R.string.modem_caps_shannon_reading -> Text(stringResource(shown), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                                                    else -> CardNote(stringResource(shown))
                                                }
                                            }
                                            AppButton(stringResource(R.string.modem_caps_reread), { readFiles() }, Modifier.fillMaxWidth().padding(16.dp), enabled = !readingFiles)
                                        }
                                    }
                                }
                            } else if (set == null || set.empty) {
                                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
                                    Spacer(Modifier.height(8.dp))
                                    CardNote(stringResource(R.string.modem_caps_none))
                                    set?.unknown?.takeIf { it.isNotEmpty() }?.let { Problem(stringResource(R.string.modem_caps_unknown, it.joinToString(", "))) }
                                    AppButton(stringResource(R.string.modem_caps_refresh), ::fish, Modifier.fillMaxWidth().padding(16.dp), enabled = !fishing && slot != null)
                                }
                            } else {
                                val fold = rememberComboFold()
                                Column(Modifier.fillMaxWidth().folding(fold)) {
                                    files?.takeIf { shannon }?.let { read ->
                                        FilesLine(read) { name -> lteChoice = name; readFiles(name) }
                                        UeCapSources(modem, read)
                                    }
                                    // Lists missing lost packets; the next log fills them in. Refresh retries a few times
                                    // itself, so this shows only after it's done.
                                    if (!fishing) for (short in set.partial) Problem(stringResource(R.string.modem_caps_partial, short.name, short.got, short.total))
                                }
                                ComboTabs(set.lte, set.endc, set.nrca, set.nrdc, fold) { shown = it }
                            }
                        }
                        }
                    }
                }
            }
        }
    }
    }
}

/** When the files don't tell which LTE file the modem uses, the candidates are offered to pick from. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilesLine(read: ShannonCombos.Result, onPick: (String) -> Unit) {
    val colors = appColors
    val asked = if (read.askedAt > 0) " · " + stringResource(R.string.modem_caps_shannon_asked, SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(read.askedAt))) else ""
    Text(
        read.set.files.joinToString(" · ") { it.removeSuffix(".binarypb") } + asked,
        style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp),
    )
    if (read.lteChoices.isNotEmpty()) {
        Text(stringResource(R.string.modem_caps_shannon_lte_pick), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp))
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (name in read.lteChoices) ChoicePill(name == read.lteFile, name.removeSuffix(".binarypb"), { if (name != read.lteFile) onPick(name) })
        }
    }
}

@Composable
private fun HeaderIcon(icon: Int, description: String, tint: Color? = null, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = tint ?: appColors.foreground, size = 20.dp, description = description)
    }
}

@Composable
internal fun Problem(text: String) {
    Text(text, style = AppType.xs, color = appColors.destructive, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
}

/** The line for a failed modem request: the modem's refusal, or what kept the request from reaching the modem. */
internal fun modemFailure(context: Context, caught: Throwable): String {
    val said = caught.message ?: caught.javaClass.simpleName
    return when ((caught as? RootFailure)?.reason) {
        null -> context.getString(R.string.modem_forcing_failed, said)
        RootFailure.Reason.NO_HELPER -> context.getString(R.string.modem_helper_silent, said)
        else -> context.getString(R.string.modem_not_reached, said)
    }
}

@Composable
internal fun CombosSummary(set: CaComboSet) {
    val colors = appColors
    CapsHeading(stringResource(R.string.modem_caps_combos))
    set.lte?.let { CapsLine("LTE CA", summary(it)) }
    set.endc?.let { CapsLine("EN-DC", summary(it)) }
    set.nrca?.let { CapsLine("NR CA", if (it.isEmpty()) stringResource(R.string.modem_caps_nrca_none) else summary(it)) }
    // Empty: the modem logged an empty NR-DC list. Null (no line): the modem doesn't name its lists.
    set.nrdc?.let { CapsLine("NR-DC", if (it.isEmpty()) stringResource(R.string.modem_caps_nrca_none) else summary(it)) }
    set.endc?.takeIf { it.isNotEmpty() }?.let { endc ->
        val nr = endc.flatMap { it.bands }.filter { it.nr }.map { it.band }.distinct().sorted()
        val lte = endc.flatMap { it.bands }.filter { !it.nr }.map { it.band }.distinct().sorted()
        CapsBands(stringResource(R.string.modem_caps_endc_nr), nr.map { "n$it" })
        CapsBands(stringResource(R.string.modem_caps_endc_lte), lte.map { "B$it" })
    }
    set.lte?.takeIf { it.isNotEmpty() }?.let { lte ->
        // Bands with four layers in some combination: the phone's 4×4 MIMO bands.
        val four = lte.flatMap { it.bands }.filter { band -> band.dlLayers.any { it >= 4 } }.map { it.band }.distinct().sorted()
        if (four.isNotEmpty()) CapsBands("4×4 MIMO", four.map { "B$it" })
    }
    // Bands with six or eight receive antennas somewhere (X105), four layers each.
    val many = remember(set) { ComboShareText.manyRx(set) }
    for ((rx, bands) in many) CapsBands("4×$rx MIMO", bands)
    if (set.unknown.isNotEmpty()) Problem(stringResource(R.string.modem_caps_unknown, set.unknown.joinToString(", ")))
    val versions = set.files.ifEmpty { listOfNotNull(set.lteVersion?.let { "0xB0CD v$it" }, set.nrVersion?.let { "0xB826 v$it" }) }.joinToString(", ")
    Text(
        stringResource(R.string.modem_caps_caught, SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(Date(set.at))) + if (versions.isNotEmpty()) " · $versions" else "",
        style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp),
    )
}

@Composable
internal fun CapsHeading(text: String) {
    Text(text, style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp))
}

@Composable
internal fun CapsLine(title: String, value: String) = CapsLine(title, AnnotatedString(value))

@Composable
internal fun CapsLine(title: String, value: AnnotatedString) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
        Text(title, style = AppType.smMedium, color = colors.foreground, modifier = Modifier.width(104.dp))
        Text(value, style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f))
    }
}

/** A line of bands ("B3 B20", "n78"), each also its highlight key; highlighted ones in their colours. */
@Composable
private fun CapsBands(title: String, bands: List<String>) {
    val ink = appColors.foreground
    val highlights = LocalHighlights.current
    CapsLine(title, buildAnnotatedString {
        bands.forEachIndexed { index, band ->
            if (index > 0) append(" ")
            withStyle(SpanStyle(color = highlights.tint(ink, band))) { append(band) }
        }
    })
}

@Composable
private fun summary(list: List<CaCombo>): String {
    if (list.isEmpty()) return "0"
    // 0xB0CD version 24 doesn't report layers.
    if (list.none { it.layersSaid }) return stringResource(R.string.modem_caps_summary_no_layers, list.size, list.maxOf { it.dlCarriers }, list.maxOf { it.ulCarriers })
    return stringResource(R.string.modem_caps_summary, list.size, list.maxOf { it.dlCarriers }, list.maxOf { it.dlStreams }, list.maxOf { it.ulCarriers })
}

/** Band picks and filters carry over between lists, so a network's bands are picked once for LTE CA and EN-DC. */
@Composable
internal fun androidx.compose.foundation.layout.ColumnScope.ComboTabs(
    lte: List<CaCombo>?,
    endc: List<CaCombo>?,
    nrca: List<CaCombo>?,
    nrdc: List<CaCombo>? = null,
    fold: ComboFold? = null,
    /** The list shown first where there is one. */
    first: ComboKind = ComboKind.LTE,
    onShown: ((ComboShown) -> Unit)? = null,
) {
    // The head over the list folds away as it scrolls; the caller's own lines above fold with it when it hands [fold].
    val head = fold ?: rememberComboFold()
    var kind by rememberSaveable { mutableStateOf(first) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var only by remember { mutableStateOf(false) }
    var repeatsHidden by remember { mutableStateOf(false) }
    // The search carries over between lists: "n78" means the same in EN-DC and NR CA.
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var focusAsked by remember { mutableStateOf(false) }
    val kinds = buildList {
        lte?.let { add(Segment(ComboKind.LTE, "LTE CA")) }
        endc?.let { add(Segment(ComboKind.ENDC, "EN-DC")) }
        nrca?.takeIf { it.isNotEmpty() }?.let { add(Segment(ComboKind.NRCA, "NR CA")) }
        nrdc?.takeIf { it.isNotEmpty() }?.let { add(Segment(ComboKind.NRDC, "NR-DC")) }
    }
    if (kinds.isEmpty()) return
    val shown = kind.takeIf { wanted -> kinds.any { it.value == wanted } } ?: kinds.first().value
    Column(Modifier.fillMaxWidth().folding(head)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Segmented(kinds, shown, { kind = it }, Modifier.weight(1f))
            Spacer(Modifier.width(6.dp))
            RoundToggle(R.drawable.ic_search, searching || query.isNotEmpty(), stringResource(R.string.modem_caps_search)) {
                searching = !searching
                focusAsked = searching
            }
        }
        Reveal(searching) { ComboSearch(query, { query = it }, focusAsked) { focusAsked = false } }
    }
    val look = rememberSaveable(saver = ComboLook.saver) { ComboLook() }
    ListSwitch(shown, Modifier.weight(1f, fill = false)) { kind ->
        val list = when (kind) {
            ComboKind.LTE -> lte
            ComboKind.ENDC -> endc
            ComboKind.NRCA -> nrca
            ComboKind.NRDC -> nrdc
        }.orEmpty()
        // Only the target list reports what is shown, not the one fading out.
        ComboList(
            kinds.firstOrNull { it.value == kind }?.label.orEmpty(), list, picked, only, { only = it }, query, searching, repeatsHidden,
            onShown.takeIf { kind == shown }, look, head,
            onRepeats = { repeatsHidden = !it },
            onClear = { picked = emptySet() },
        ) { band -> picked = if (band in picked) picked - band else picked + band }
    }
}

@Composable
private fun ListSwitch(kind: ComboKind, modifier: Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.(ComboKind) -> Unit) {
    val shift = with(LocalDensity.current) { 24.dp.roundToPx() }
    androidx.compose.animation.AnimatedContent(
        kind, modifier,
        transitionSpec = {
            val side = if (targetState.ordinal > initialState.ordinal) 1 else -1
            (
                androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200, delayMillis = 40)) +
                    androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(260, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { side * shift }
                ) togetherWith (
                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(110)) +
                    androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(180)) { -side * shift / 2 }
                )
        },
        label = "combo-list",
    ) { shown -> Column(Modifier.fillMaxWidth()) { content(shown) } }
}

/** View state kept across ComboTabs' lists: whether the band picker is open, and ComboSheet's sort column and order. */
@androidx.compose.runtime.Stable
internal class ComboLook(open: Boolean = false, sort: ComboSort = ComboSort.NUMBER, descending: Boolean = false) {
    var open by mutableStateOf(open)
    var sort by mutableStateOf(sort)
    var descending by mutableStateOf(descending)

    /** Sorts by a tapped column in its default direction; tapping it again reverses the order. */
    fun sortBy(by: ComboSort) {
        if (by == sort) descending = !descending else {
            sort = by
            descending = by.firstDescending
        }
    }

    companion object {
        val saver = androidx.compose.runtime.saveable.listSaver<ComboLook, Any>(
            save = { listOf(it.open, it.sort.name, it.descending) },
            restore = { ComboLook(it[0] as Boolean, ComboSort.valueOf(it[1] as String), it[2] as Boolean) },
        )
    }
}

/**
 * A combination list filtered by the search [query] (ComboQuery) and the picked bands (BandPick). With [only], just
 * the combinations of picked bands, counting bands the search names as picked; otherwise those containing every
 * picked band. Bands picked in another list but absent here are ignored. [repeatsHidden] hides combinations with a
 * band twice (n78+n78), except repeats the search names (RepeatPick).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun androidx.compose.foundation.layout.ColumnScope.ComboList(
    name: String,
    list: List<CaCombo>,
    picked: Set<String>,
    only: Boolean,
    onOnly: (Boolean) -> Unit,
    query: String,
    searching: Boolean,
    repeatsHidden: Boolean,
    onShown: ((ComboShown) -> Unit)?,
    look: ComboLook,
    fold: ComboFold?,
    onRepeats: (shown: Boolean) -> Unit,
    onClear: () -> Unit,
    onPick: (String) -> Unit,
) {
    val colors = appColors
    val bands = remember(list) {
        list.flatMap { it.bands }.distinctBy { it.name }.sortedWith(compareBy({ it.nr }, { it.band })).map { it.name }
    }
    val search = remember(query) { ComboQuery(query) }
    val pick = remember(bands, picked, only, search) {
        val here = picked intersect bands.toSet()
        BandPick(if (only) here + search.bands else here, only)
    }
    val found = remember(list, pick, search) {
        list.withIndex().filter { (_, combo) -> pick.matches(combo) && search.matches(combo) }
    }
    val offered = remember(found, search) { RepeatPick.offered(found.map { it.value }, emptySet(), search.repeats) }
    val repeats = remember(bands, repeatsHidden, search) { RepeatPick(if (repeatsHidden) bands.toSet() else emptySet(), search.repeats) }
    val rows = remember(found, repeats) { found.filter { (_, combo) -> repeats.matches(combo) } }
    // Scroll to the top on a filter change: rows added above the one in view would stay out of sight.
    val scroll = rememberLazyListState()
    LaunchedEffect(list, pick, search, repeats) {
        scroll.scrollToItem(0)
        fold?.open()
    }
    val open = look.open
    val chosen = bands.filter { it in picked }
    val narrowing = searching || open || query.isNotEmpty() || chosen.isNotEmpty() || repeatsHidden
    // For sharing: the shown rows and a description of the filters.
    if (onShown != null) {
        val filter = remember(search, query, chosen, only, repeatsHidden) {
            listOfNotNull(
                query.trim().takeIf { !search.empty }?.let { "“$it”" },
                chosen.takeIf { it.isNotEmpty() }?.joinToString(" ", transform = ::chipName)?.let { if (only) "bands $it only" else "with $it" },
                "without the same band twice".takeIf { repeatsHidden },
            ).joinToString(" · ")
        }
        LaunchedEffect(name, rows, filter) { onShown(ComboShown(name, list.size, rows, filter)) }
    }
    Column(Modifier.fillMaxWidth().folding(fold)) {
        Reveal(narrowing && (offered.isNotEmpty() || repeatsHidden)) {
            Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp)) {
                Row(
                    Modifier.pressable({ onRepeats(repeatsHidden) }, shape = RoundedCornerShape(8.dp), pressedScale = 0.96f).padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TickBox(!repeatsHidden)
                    // A band twice means two non-contiguous carriers ("66A+66A"), not one contiguous block (66C).
                    val pair = offered.firstOrNull()?.let { "${it}A+${it}A" } ?: "xA+xA"
                    Text(stringResource(R.string.modem_caps_show_repeats, pair), style = AppType.xs, color = if (!repeatsHidden) colors.foreground else colors.mutedForeground)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp).pressable({ look.open = !open }, shape = RoundedCornerShape(8.dp), pressedScale = 0.99f).padding(start = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.modem_caps_pick_bands), style = AppType.xs, color = colors.mutedForeground)
                if (chosen.isNotEmpty()) {
                    Text(
                        chosen.joinToString(" ", transform = ::chipName), style = AppType.xsMedium, color = colors.foreground,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                }
                FoldArrow(open, colors.mutedForeground, 12.dp)
            }
            if (chosen.isNotEmpty()) {
                val clear = stringResource(R.string.modem_caps_unpick)
                Box(Modifier.size(28.dp).pressable(onClear, shape = CircleShape), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 14.dp, description = clear)
                }
            }
        }
        Reveal(open) {
            FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (band in bands) ToggleChip(band in picked, chipName(band), { onPick(band) })
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.modem_caps_shown, rows.size, list.size), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
            Row(
                Modifier.pressable({ onOnly(!only) }, shape = RoundedCornerShape(8.dp), pressedScale = 0.96f).padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TickBox(only)
                Text(stringResource(R.string.modem_caps_only_picked), style = AppType.xs, color = if (only) colors.foreground else colors.mutedForeground)
            }
        }
    }
    ComboSheet(rows, scroll, look, fold)
}

/** Requests focus only when [focusAsked], not each time the field reappears. */
@Composable
private fun ComboSearch(query: String, onQuery: (String) -> Unit, focusAsked: Boolean, onFocused: () -> Unit) {
    val colors = appColors
    val focus = LocalFocusManager.current
    val asked = remember { FocusRequester() }
    AppTextField(
        query, onQuery, stringResource(R.string.modem_caps_search_hint),
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp).focusRequester(asked),
        icon = R.drawable.ic_search,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        trailing = if (query.isNotEmpty()) ({
            Box(Modifier.size(24.dp).pressable({ onQuery("") }, shape = CircleShape), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 14.dp)
            }
        }) else null,
    )
    LaunchedEffect(focusAsked) {
        if (focusAsked) {
            asked.requestFocus()
            onFocused()
        }
    }
}

private fun chipName(band: String): String = if (band.startsWith("n")) band else "B$band"

internal fun downlink(combo: CaCombo, ink: Color, nr: Color, muted: Color, highlights: HighlightInks? = null): AnnotatedString = buildAnnotatedString {
    combo.downBands.forEachIndexed { index, band ->
        if (index > 0) withStyle(SpanStyle(color = muted)) { append(" + ") }
        val color = if (band.nr) nr else ink
        withStyle(SpanStyle(color = highlights?.tint(color, bandKey(band)) ?: color, fontWeight = FontWeight(600))) { append(band.name + band.dlClass) }
        withStyle(SpanStyle(color = muted, fontSize = 9.sp, baselineShift = BaselineShift.Superscript)) { append(band.dlLayersText) }
        // A slight shift, not a full subscript, which would hang below the line and make the row taller.
        if (band.dlMhz.isNotEmpty()) withStyle(SpanStyle(color = muted, fontSize = 9.sp, baselineShift = BaselineShift(-0.15f))) { append(band.mhzText) }
    }
}

internal fun uplink(combo: CaCombo, ink: Color, muted: Color, highlights: HighlightInks? = null): AnnotatedString = buildAnnotatedString {
    val up = combo.bands.filter { it.ulClass != null }
    if (up.isEmpty()) {
        withStyle(SpanStyle(color = muted)) { append("—") }
        return@buildAnnotatedString
    }
    up.forEachIndexed { index, band ->
        if (index > 0) withStyle(SpanStyle(color = muted)) { append(" + ") }
        withStyle(SpanStyle(color = highlights?.tint(ink, bandKey(band)) ?: ink, fontWeight = FontWeight(600))) { append(band.name + band.ulClass) }
        if (band.ulLayers.any { it > 1 }) withStyle(SpanStyle(color = muted, fontSize = 9.sp, baselineShift = BaselineShift.Superscript)) { append(band.ulLayers.joinToString("")) }
    }
}

/** How long to wait for the lists after the re-attach. */
private const val WAIT_MS = 25_000L

/** How long the NR lists may lag the re-attach before NR is toggled, and how long to wait after the toggle. */
private const val NR_WAIT_MS = 8_000L
private const val NR_CYCLE_WAIT_MS = 15_000L
/** How long before the request a list may be dated and still count. */
private const val EARLY_MS = 2_000L

/** Extra rounds to request when a list arrives incomplete. */
private const val FILL_ROUNDS = 3

/** The lists arrive one helper round at a time; they're complete once this long passes with nothing new. */
private const val SETTLE_MS = 3_000L
private const val SETTLE_MAX_MS = 30_000L

/** Waits until the lists of the SIM in [slot] stop coming. */
private suspend fun settled(modem: ModemMonitor, slot: Int) {
    withTimeoutOrNull(SETTLE_MAX_MS) {
        var last = modem.combos.value[slot]?.at
        while (true) {
            kotlinx.coroutines.delay(SETTLE_MS)
            val now = modem.combos.value[slot]?.at
            if (now == last) break
            last = now
        }
    }
}
