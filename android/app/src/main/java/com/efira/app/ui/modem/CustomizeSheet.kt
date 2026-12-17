package com.efira.app.ui.modem

import com.efira.app.core.HighlightPlace
import android.os.Build
import android.telephony.TelephonyManager
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.core.CaLayout
import com.efira.app.core.CellIdFormat
import com.efira.app.core.CellsHead
import com.efira.app.core.NamesSide
import com.efira.app.core.ChartLine
import com.efira.app.core.ListOrder
import com.efira.app.core.MessagePane
import com.efira.app.core.NumberFormat
import com.efira.app.core.Settings
import com.efira.app.core.SimScoped
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.components.screenChange
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.FieldError
import com.efira.app.ui.settings.FieldLabel
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.SelectField
import com.efira.app.ui.settings.SelectOption
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetDialog
import com.efira.app.ui.settings.SetInput
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

/**
 * On a dual-SIM phone each choice is for all SIMs or one ([SimScoped]); a SIM's own choice wins over the one for all.
 */
@Composable
internal fun CustomizeSheet(visible: Boolean, onDismiss: () -> Unit, services: EfiraApp.Services, sim: ResolvedSim?, sims: List<ResolvedSim>) {
    val colors = appColors
    val context = LocalContext.current
    val settings = services.settings
    // Null: all SIMs, else a slot. Per-SIM scopes stay offered while a SIM has own choices left, even with one SIM.
    var picked by rememberSaveable { mutableStateOf<Int?>(null) }
    val ownFirst = rememberHasOwn(settings, 0)
    val ownSecond = rememberHasOwn(settings, 1)
    val slots = remember { modemSlots(context) }
    val dual = sims.size > 1 || slots > 1 || ownFirst || ownSecond
    val scope = picked.takeIf { dual }
    val shown = if (scope == null) sim else sims.firstOrNull { it.sim.slot == scope }

    val stored = settings.modemLegends.inScope(scope)
    val base = remember(stored.all) { Legends.parse(stored.all) }
    val own = remember(stored.value, stored.own) { if (stored.own) Legends.parse(stored.value) else Legends.DEFAULT }
    val legends = if (scope == null) base else base.under(own)
    var editing by remember { mutableStateOf<LegendKey?>(null) }
    fun save(key: LegendKey, legend: Legend?) {
        if (scope == null) stored.set(base.with(key, legend).toJson())
        else own.with(key, legend, base).toJson().let { if (it.isEmpty()) stored.toAll() else stored.set(it) }
    }
    fun changed(key: LegendKey) = if (scope == null) base.changed(key) else own.changed(key)

    var section by rememberSaveable { mutableStateOf<CustomizeSection?>(null) }

    GlassModalSheet(visible, {
        editing = null
        section = null
        onDismiss()
    }, cornerRadius = 14.dp) {
        BackHandler(visible && (editing != null || section != null)) { if (editing != null) editing = null else section = null }
        val open = editing
        val inSection = section
        Row(
            Modifier.fillMaxWidth().padding(start = if (open != null || inSection != null) 6.dp else 16.dp, end = 10.dp, bottom = 8.dp).height(40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (open != null || inSection != null) {
                SheetIcon(R.drawable.ic_arrow_left, stringResource(R.string.action_back)) { if (open != null) editing = null else section = null }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        open != null -> "${open.rat?.label ?: stringResource(R.string.customize_legend_rates)} · ${open.title}"
                        inSection != null -> stringResource(inSection.title)
                        else -> stringResource(R.string.modem_customize)
                    },
                    style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1,
                )
                if (open != null) {
                    val whose = scope?.let { " · " + stringResource(R.string.customize_scope_sim, it + 1) }.orEmpty()
                    Text(open.unit + whose, style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
                }
            }
            if (open != null && changed(open)) {
                SheetIcon(R.drawable.ic_undo, stringResource(if (scope == null) R.string.customize_reset else R.string.customize_to_all)) { save(open, null) }
            }
        }
        if (open == null && dual) {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp)) {
                Segmented(
                    listOf(
                        Segment<Int?>(null, stringResource(R.string.customize_scope_all)),
                        Segment<Int?>(0, stringResource(R.string.customize_scope_sim, 1)),
                        Segment<Int?>(1, stringResource(R.string.customize_scope_sim, 2)),
                    ),
                    scope, { picked = it },
                )
                Text(
                    if (scope == null) stringResource(R.string.customize_scope_all_note) else stringResource(R.string.customize_scope_note, scope + 1),
                    style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
        Hairline(colors.border)
        // key(scope) below: a scope change rebuilds the page without sliding.
        AnimatedContent(
            CustomizePage(inSection, open),
            Modifier.weight(1f, fill = false),
            transitionSpec = { screenChange(forward = targetState.depth > initialState.depth) },
            label = "customize-page",
        ) { page ->
            val pageLegend = page.legend
            val pageSection = page.section
            key(scope) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    when {
                        pageLegend != null -> LegendEditor(pageLegend, legends.of(pageLegend)) { save(pageLegend, it) }
                        pageSection == null -> {
                            for (each in CustomizeSection.entries) {
                                val mark = if (scope != null && rememberHasOwn(each.settings(settings), scope)) stringResource(R.string.customize_own, scope + 1) else null
                                SectionRow(each, mark) { section = each }
                                if (each != CustomizeSection.entries.last()) Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f), Modifier.padding(start = 52.dp))
                            }
                            val slot = scope
                            if (slot != null && (if (slot == 0) ownFirst else ownSecond)) {
                                SetButton(
                                    stringResource(R.string.customize_scope_reset, slot + 1), { settings.simScoped.forEach { it.clear(slot) } },
                                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp), icon = R.drawable.ic_undo,
                                )
                            }
                            Spacer(Modifier.height(16.dp))
                        }
                        pageSection == CustomizeSection.PAGES -> {
                            NamesSideOption(settings.modemNamesSide.inScope(scope))
                            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            HintSwitch(R.string.modem_dense_pages, R.string.modem_dense_pages_hint, settings.modemDensePages.inScope(scope))
                            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            HintSwitch(R.string.modem_title_voice, R.string.modem_title_voice_hint, settings.modemTitleVoice.inScope(scope))
							Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            HintSwitch(R.string.modem_nr_csi, R.string.modem_nr_csi_hint, settings.modemNrCsi.inScope(scope))
                            Spacer(Modifier.height(16.dp))
                        }
                        pageSection == CustomizeSection.IDS -> {
                            val network = shown?.primary?.cell
                            PciOption(settings.pciFormat.inScope(scope), network?.takeIf { it.rat == Rat.LTE || it.rat == Rat.NR }?.pci)
                            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            NciOptions(services, scope, network?.mcc, network?.mnc, shown?.let { it.operator?.title ?: it.sim.carrier.ifEmpty { null } })
                            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            IdFormatOptions(settings, scope, shown)
                            Spacer(Modifier.height(16.dp))
                        }
                        pageSection == CustomizeSection.CELLS -> {
                            CellsHeadOption(settings.modemCellsHead.inScope(scope))
                            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            val rows = listOf(settings.modemRowsNrNsa, settings.modemRowsNrSa, settings.modemRowsLte, settings.modemRowsOlder).map { it.inScope(scope) }
                            // Turning dense rows on resets the row counts to 0 (all).
                            HintSwitch(R.string.modem_dense_rows, R.string.modem_dense_rows_hint, settings.modemDenseRows.inScope(scope)) { rows.forEach { it.set(0) } }
                            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            HintSwitch(R.string.modem_serving_shade, R.string.modem_serving_shade_hint, settings.modemServingShade.inScope(scope))
                            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            HintSwitch(R.string.modem_same_cell_beams, R.string.modem_same_cell_beams_hint, settings.modemSameCellBeams.inScope(scope))
                            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                            Text(stringResource(R.string.modem_rows), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp))
                            TableRowsOption("NR-NSA", rows[0])
                            TableRowsOption("NR-SA", rows[1])
                            TableRowsOption("LTE", rows[2])
                            TableRowsOption("WCDMA, GSM", rows[3])
                            Spacer(Modifier.height(16.dp))
                        }
                        pageSection == CustomizeSection.CA -> {
                            val scc = settings.modemSccInk.inScope(scope)
                            CompositionLocalProvider(LocalSccInk provides scc.value) {
                                CaLayoutOption(settings.modemCaLayout.inScope(scope))
                                Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                                SccInkOption(scc)
                            }
                            Spacer(Modifier.height(16.dp))
                        }
                        pageSection == CustomizeSection.HIGHLIGHTS -> {
                            // The shown SIM's bands and channels now, cells in use first, to add with a tap.
                            val seen = shown?.let { sim -> (listOfNotNull(sim.primary) + sim.secondary + sim.neighbours).map { it.cell } }.orEmpty()
                                .flatMap { listOfNotNull(bandKey(it), channelKey(it)) }.distinct()
                            HighlightsOption(settings.modemHighlights.inScope(scope), seen, HighlightPlace.entries.associateWith { settings.highlightPlace(it).inScope(scope) })
                            Spacer(Modifier.height(16.dp))
                        }
                        pageSection == CustomizeSection.CHART -> {
                            ChartOptions(settings.modemChartLine.inScope(scope), settings.modemChartFill.inScope(scope))
                            Spacer(Modifier.height(16.dp))
                        }
                        pageSection == CustomizeSection.LISTS -> {
                            ListOrderOption(settings.modemListOrder.inScope(scope))
                            Hairline(appColors.border.copy(alpha = appColors.border.alpha * 0.6f))
                            MessagePaneOption(settings.modemMessagePane.inScope(scope))
                            Hairline(appColors.border.copy(alpha = appColors.border.alpha * 0.6f))
                            SignallingSwitch(R.string.modem_signalling_hints, settings.modemSignallingHints.inScope(scope))
                            Hairline(appColors.border.copy(alpha = appColors.border.alpha * 0.6f))
                            SignallingSwitch(R.string.modem_signalling_headers, settings.modemSignallingHeaders.inScope(scope))
                            Hairline(appColors.border.copy(alpha = appColors.border.alpha * 0.6f))
                            SignallingSwitch(R.string.modem_signalling_follow, settings.modemSignallingFollow.inScope(scope))
                            Spacer(Modifier.height(16.dp))
                        }
                        else -> {
                            // Rates (no RAT) last: they colour only the map track.
                            for (rat in listOf(Rat.LTE, Rat.NR, Rat.WCDMA, Rat.GSM, null)) {
                                Text(rat?.label ?: stringResource(R.string.customize_legend_rates), style = AppType.xsSemibold, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 2.dp))
                                for (item in LegendKey.entries.filter { it.rat == rat }) {
                                    val mark = when {
                                        scope != null && own.changed(item) -> stringResource(R.string.customize_own, scope + 1) to colors.primary
                                        base.changed(item) -> stringResource(R.string.customize_changed) to if (scope == null) colors.primary else colors.mutedForeground
                                        else -> null
                                    }
                                    LegendRow(item, legends.of(item), mark) { editing = item }
                                }
                            }
                            if (scope == null && base.custom.isNotEmpty()) {
                                SetButton(
                                    stringResource(R.string.customize_reset_all), { stored.set("") },
                                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), icon = R.drawable.ic_undo,
                                )
                            }
                            if (scope != null && own.custom.isNotEmpty()) {
                                SetButton(
                                    stringResource(R.string.customize_legends_to_all), { stored.toAll() },
                                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), icon = R.drawable.ic_undo,
                                )
                            }
                            Spacer(Modifier.height(16.dp))
                        }
                    }
                }
            }
        }
    }
}

/** A page of the sheet; [depth] sets the slide direction. */
private data class CustomizePage(val section: CustomizeSection?, val legend: LegendKey?) {
    val depth: Int get() = if (legend != null) 2 else if (section != null) 1 else 0
}

private enum class CustomizeSection(@StringRes val title: Int, @StringRes val hint: Int, @DrawableRes val icon: Int) {
    PAGES(R.string.customize_pages, R.string.customize_pages_hint, R.drawable.ic_maximize),
    IDS(R.string.customize_ids, R.string.customize_ids_hint, R.drawable.ic_label),
    CELLS(R.string.customize_cells, R.string.customize_cells_hint, R.drawable.ic_tower),
    CA(R.string.customize_ca, R.string.customize_ca_hint, R.drawable.ic_layers),
    HIGHLIGHTS(R.string.customize_highlights, R.string.customize_highlights_hint, R.drawable.ic_palette),
    CHART(R.string.customize_chart, R.string.customize_chart_hint, R.drawable.ic_wave_square),
    LISTS(R.string.customize_lists, R.string.customize_lists_hint, R.drawable.ic_list),
    LEGEND(R.string.customize_legend, R.string.customize_legend_hint, R.drawable.ic_sliders);

    /** The settings this section changes, to mark a SIM that has its own values there. */
    fun settings(settings: Settings): List<SimScoped<*>> = with(settings) {
        when (this@CustomizeSection) {
            PAGES -> listOf(modemNamesSide, modemDensePages, modemTitleVoice, modemNrCsi)
            IDS -> listOf(pciFormat, nrCellIdFormat, gnbLength, tacFormat, lteCellIdFormat, wcdmaLacFormat, wcdmaCellIdFormat, gsmLacFormat, gsmCellIdFormat)
            CELLS -> listOf(modemCellsHead, modemDenseRows, modemServingShade, modemSameCellBeams, modemRowsNrNsa, modemRowsNrSa, modemRowsLte, modemRowsOlder)
            CA -> listOf(modemCaLayout, modemSccInk)
            HIGHLIGHTS -> listOf(modemHighlights) + HighlightPlace.entries.map { highlightPlace(it) }
            CHART -> listOf(modemChartLine, modemChartFill)
            LISTS -> listOf(modemListOrder, modemMessagePane, modemSignallingHints, modemSignallingHeaders, modemSignallingFollow)
            LEGEND -> listOf(modemLegends)
        }
    }
}

@Composable
private fun SectionRow(section: CustomizeSection, mark: String?, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(onClick, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AppIcon(section.icon, tint = colors.mutedForeground, size = 22.dp)
        Column(Modifier.weight(1f)) {
            Text(stringResource(section.title), style = AppType.smMedium, color = colors.foreground, maxLines = 1)
            Text(stringResource(section.hint), style = AppType.xs, color = colors.mutedForeground, maxLines = 2)
            if (mark != null) Text(mark, style = AppType.xs, color = colors.primary, maxLines = 1)
        }
        AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
    }
}

/** Active modem count: 2 on a dual-SIM phone, 1 while it is set to a single SIM. */
private fun modemSlots(context: android.content.Context): Int = runCatching {
    val telephony = context.getSystemService(TelephonyManager::class.java) ?: return@runCatching 1
    @Suppress("DEPRECATION")
    if (Build.VERSION.SDK_INT >= 30) telephony.activeModemCount else telephony.phoneCount
}.getOrDefault(1)

/** True if the SIM in [slot] has its own value for any SIM-scoped setting. */
@Composable
private fun rememberHasOwn(settings: Settings, slot: Int): Boolean = rememberHasOwn(settings.simScoped, slot)

/** True if the SIM in [slot] has its own value for any of [scoped]. */
@Composable
private fun rememberHasOwn(scoped: List<SimScoped<*>>, slot: Int): Boolean {
    val flow: Flow<Boolean> = remember(scoped, slot) {
        val owns = scoped.map { it.own(slot).state }
        if (owns.isEmpty()) flowOf(false) else combine(owns) { values -> values.any { it != null } }
    }
    return flow.collectAsStateWithLifecycle(false).value
}

/** A SIM-scoped setting read and written in one scope: all SIMs ([scope] null) or one SIM. */
@Immutable
internal class InScope<T>(
    val scope: Int?,
    /** The effective value: the SIM's own, else the one for all. */
    val value: T,
    /** The choice for all SIMs. */
    val all: T,
    /** In a SIM's scope: the SIM has its own value. */
    val own: Boolean,
    /** In the all-SIMs scope: slots with their own value, which a change for all doesn't reach. */
    val ownElsewhere: List<Int>,
    private val write: (T) -> Unit,
    private val clear: () -> Unit,
) {
    fun set(value: T) = write(value)

    /** Drops the SIM's own value, so it follows the choice for all SIMs again. */
    fun toAll() = clear()
}

@Composable
internal fun <T> SimScoped<T>.inScope(scope: Int?): InScope<T> {
    val setting = this
    val all by all.state.collectAsStateWithLifecycle()
    val first by own(0).state.collectAsStateWithLifecycle()
    val second by own(1).state.collectAsStateWithLifecycle()
    val owns = listOf(first, second)
    val mine = scope?.let { owns.getOrNull(it) }
    return InScope(
        scope = scope,
        value = mine ?: all,
        all = all,
        own = mine != null,
        ownElsewhere = if (scope == null) owns.indices.filter { owns[it] != null } else emptyList(),
        write = { setting.set(scope, it) },
        clear = { if (scope != null) setting.clear(scope) },
    )
}

@Composable
internal fun ScopedTitle(title: String, state: InScope<*>, modifier: Modifier = Modifier, style: TextStyle = AppType.smMedium) {
    val colors = appColors
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = style, color = colors.foreground)
            val scope = state.scope
            val note = when {
                scope != null && state.own -> stringResource(R.string.customize_own, scope + 1)
                state.ownElsewhere.isNotEmpty() -> stringResource(R.string.customize_own_elsewhere, state.ownElsewhere.joinToString(", ") { (it + 1).toString() })
                else -> null
            }
            if (note != null) Text(note, style = AppType.xs, color = if (state.own) colors.primary else colors.mutedForeground)
        }
        if (state.own) {
            Box(Modifier.size(32.dp).pressable(state::toAll, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_undo, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.customize_to_all))
            }
        }
    }
}

@Composable
internal fun ScopedStackedRow(title: String, state: InScope<*>, control: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScopedTitle(title, state)
        control()
    }
}

@Composable
internal fun <T> ScopedSelectRow(title: String, state: InScope<T>, options: List<SelectOption<T>>, width: Dp) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        ScopedTitle(title, state, Modifier.weight(1f).padding(end = 8.dp), AppType.sm)
        SelectField(state.value, options, state::set, Modifier.width(width))
    }
}

/** Examples use the SIM's own cell of each technology when it has one, else made-up values. */
@Composable
private fun IdFormatOptions(settings: Settings, scope: Int?, sim: ResolvedSim?) {
    val cells = sim?.let { listOfNotNull(it.primary) + it.secondary + it.neighbours }.orEmpty().map { it.cell }
    fun example(rat: Rat) = cells.firstOrNull { it.rat == rat && it.cellId != null }
    val lte = example(Rat.LTE)?.cellId ?: 30805761L
    val wcdma = example(Rat.WCDMA)?.cellId ?: 30213330L
    val gsm = example(Rat.GSM)?.cellId ?: 21573L
    val tac = cells.firstOrNull { (it.rat == Rat.LTE || it.rat == Rat.NR) && it.tac != null }?.tac ?: 41003
    val wcdmaLac = cells.firstOrNull { it.rat == Rat.WCDMA && it.tac != null }?.tac ?: 3012
    val gsmLac = cells.firstOrNull { it.rat == Rat.GSM && it.tac != null }?.tac ?: 3012
    val decimal = stringResource(R.string.modem_nci_decimal)
    val hex = stringResource(R.string.modem_nci_hex)
    fun numbers(value: Int) = NumberFormat.entries.map { SelectOption(it, if (it == NumberFormat.HEX) hex else decimal, hint = it.write(value.toLong())) }
    @Composable
    fun identities(id: Long, cellBits: Int, split: Int, splitHex: Int) = listOf(
        SelectOption(CellIdFormat.DECIMAL, decimal, hint = CellIdFormat.DECIMAL.write(id, cellBits)),
        SelectOption(CellIdFormat.HEX, hex, hint = CellIdFormat.HEX.write(id, cellBits)),
        SelectOption(CellIdFormat.SPLIT, stringResource(split), hint = CellIdFormat.SPLIT.write(id, cellBits)),
        SelectOption(CellIdFormat.SPLIT_HEX, stringResource(splitHex), hint = CellIdFormat.SPLIT_HEX.write(id, cellBits)),
    )
    Spacer(Modifier.height(12.dp))
    ScopedSelectRow(
        stringResource(R.string.modem_lte_cell_format), settings.lteCellIdFormat.inScope(scope),
        identities(lte, IdFormats.LTE_CELL_BITS, R.string.modem_cell_enb, R.string.modem_cell_enb_hex), FORMAT_WIDTH,
    )
    ScopedSelectRow(stringResource(R.string.modem_tac_format), settings.tacFormat.inScope(scope), numbers(tac), FORMAT_WIDTH)
    ScopedSelectRow(
        stringResource(R.string.modem_wcdma_cell_format), settings.wcdmaCellIdFormat.inScope(scope),
        identities(wcdma, IdFormats.WCDMA_CELL_BITS, R.string.modem_cell_rnc, R.string.modem_cell_rnc_hex), FORMAT_WIDTH,
    )
    ScopedSelectRow(stringResource(R.string.modem_wcdma_lac_format), settings.wcdmaLacFormat.inScope(scope), numbers(wcdmaLac), FORMAT_WIDTH)
    ScopedSelectRow(stringResource(R.string.modem_gsm_cell_format), settings.gsmCellIdFormat.inScope(scope), numbers(gsm.toInt()), FORMAT_WIDTH)
    ScopedSelectRow(stringResource(R.string.modem_gsm_lac_format), settings.gsmLacFormat.inScope(scope), numbers(gsmLac), FORMAT_WIDTH)
    Spacer(Modifier.height(6.dp))
}

/** Wide enough for "eNB / Cell (hex)". */
private val FORMAT_WIDTH = 168.dp

@Composable
private fun NamesSideOption(state: InScope<NamesSide>) {
    ScopedStackedRow(stringResource(R.string.modem_names_side), state) {
        SelectField(
            state.value,
            listOf(
                SelectOption(NamesSide.VALUES, stringResource(R.string.modem_names_side_values)),
                SelectOption(NamesSide.LEFT, stringResource(R.string.modem_names_side_left)),
            ),
            state::set,
        )
        Text(stringResource(R.string.modem_names_side_hint), style = AppType.xs, color = appColors.mutedForeground)
    }
}

@Composable
private fun CellsHeadOption(state: InScope<CellsHead>) {
    ScopedStackedRow(stringResource(R.string.modem_cells_head), state) {
        SelectField(
            state.value,
            listOf(
                SelectOption(CellsHead.CENTRED, stringResource(R.string.modem_cells_head_centred)),
                SelectOption(CellsHead.WIDE, stringResource(R.string.modem_cells_head_wide)),
                SelectOption(CellsHead.TILES, stringResource(R.string.modem_cells_head_tiles)),
                SelectOption(CellsHead.COMPACT, stringResource(R.string.modem_cells_head_compact)),
                SelectOption(CellsHead.OFF, stringResource(R.string.modem_cells_head_off)),
            ),
            state::set,
        )
    }
}

@Composable
private fun CaLayoutOption(state: InScope<CaLayout>) {
    ScopedStackedRow(stringResource(R.string.modem_ca_layout), state) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SelectField(
                state.value,
                listOf(
                    SelectOption(CaLayout.ONE_BLOCK, stringResource(R.string.modem_ca_layout_block)),
                    SelectOption(CaLayout.TWO_COLUMNS, stringResource(R.string.modem_ca_layout_columns)),
                    SelectOption(CaLayout.TABLES, stringResource(R.string.modem_ca_layout_tables)),
                    SelectOption(CaLayout.CARDS, stringResource(R.string.modem_ca_layout_cards)),
                ),
                state::set,
            )
            CaLayoutPreview(state.value)
        }
    }
}

@Composable
private fun ChartOptions(line: InScope<ChartLine>, fill: InScope<Boolean>) {
    ScopedStackedRow(stringResource(R.string.modem_chart_line), line) {
        SelectField(
            line.value,
            listOf(
                SelectOption(ChartLine.STRAIGHT, stringResource(R.string.modem_chart_line_straight)),
                SelectOption(ChartLine.STEPS, stringResource(R.string.modem_chart_line_steps)),
            ),
            line::set,
        )
    }
    Hairline(appColors.border.copy(alpha = appColors.border.alpha * 0.6f))
    Row(
        Modifier.fillMaxWidth().pressable({ fill.set(!fill.value) }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ScopedTitle(stringResource(R.string.modem_chart_fill), fill, Modifier.weight(1f).padding(end = 12.dp), AppType.sm)
        AppSwitch(fill.value, onToggle = { fill.set(!fill.value) })
    }
}

@Composable
private fun SignallingSwitch(@androidx.annotation.StringRes title: Int, state: InScope<Boolean>) {
    Row(
        Modifier.fillMaxWidth().pressable({ state.set(!state.value) }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ScopedTitle(stringResource(title), state, Modifier.weight(1f).padding(end = 12.dp), AppType.sm)
        AppSwitch(state.value, onToggle = { state.set(!state.value) })
    }
}

/** [onOn] runs when the switch is turned on. */
@Composable
internal fun HintSwitch(@StringRes title: Int, @StringRes hint: Int, state: InScope<Boolean>, onOn: () -> Unit = {}) {
    val toggle = { val on = !state.value; state.set(on); if (on) onOn() }
    Row(
        Modifier.fillMaxWidth().pressable(toggle, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            ScopedTitle(stringResource(title), state, style = AppType.sm)
            Text(stringResource(hint), style = com.efira.app.ui.settings.DescriptionStyle, color = appColors.mutedForeground, modifier = Modifier.padding(top = 1.dp))
        }
        AppSwitch(state.value, onToggle = toggle)
    }
}

@Composable
private fun ListOrderOption(state: InScope<ListOrder>) {
    ScopedStackedRow(stringResource(R.string.modem_list_newest), state) {
        SelectField(
            state.value,
            listOf(
                SelectOption(ListOrder.NEWEST_ON_TOP, stringResource(R.string.modem_list_newest_top)),
                SelectOption(ListOrder.NEWEST_AT_BOTTOM, stringResource(R.string.modem_list_newest_bottom)),
            ),
            state::set,
        )
    }
}

@Composable
private fun MessagePaneOption(state: InScope<MessagePane>) {
    ScopedStackedRow(stringResource(R.string.modem_message_pane), state) {
        SelectField(
            state.value,
            listOf(
                SelectOption(MessagePane.OVERVIEW, stringResource(R.string.modem_message_pane_overview)),
                SelectOption(MessagePane.FIELDS, stringResource(R.string.modem_message_pane_fields)),
            ),
            state::set,
        )
    }
}

@Composable
internal fun SheetIcon(icon: Int, description: String, onClick: () -> Unit) {
    Box(Modifier.size(36.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = appColors.foreground, size = 18.dp, description = description)
    }
}

@Composable
private fun LegendRow(key: LegendKey, legend: Legend, mark: Pair<String, Color>?, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().pressable(onClick, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(key.title, style = AppType.sm, color = colors.foreground, maxLines = 1)
                Text("  ${key.unit}", style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
            }
            if (mark != null) Text(mark.first, style = AppType.xs, color = mark.second, maxLines = 1)
        }
        LegendStrip(legend, Modifier.width(120.dp).height(10.dp), even = key.rat == null)
        AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
    }
}

/** Ranges by their size, or [even]: one width each (rates, whose steps grow by about three times each). */
@Composable
private fun LegendStrip(legend: Legend, modifier: Modifier, even: Boolean = false) {
    Canvas(modifier.clip(RoundedCornerShape(3.dp))) {
        val span = (legend.top - legend.bottom).takeIf { it > 0 } ?: return@Canvas
        val last = legend.colors.size
        for (index in legend.colors.indices) {
            val from = if (even) (last - 1 - index) * size.width / last else ((legend.bounds[index + 1] - legend.bottom) / span * size.width).toFloat()
            val to = if (even) (last - index) * size.width / last else ((legend.bounds[index] - legend.bottom) / span * size.width).toFloat()
            drawRect(legend.colors[index], Offset(from, 0f), Size((to - from).coerceAtLeast(0f), size.height))
        }
    }
}

private sealed interface LegendAsk {
    data class Bound(val index: Int) : LegendAsk
    data class Split(val range: Int) : LegendAsk
    data class Paint(val range: Int) : LegendAsk
}

@Composable
private fun LegendEditor(key: LegendKey, legend: Legend, onChange: (Legend) -> Unit) {
    val colors = appColors
    var ask by remember { mutableStateOf<LegendAsk?>(null) }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.legend_editor_hint), style = AppType.xs, color = colors.mutedForeground)
        LegendStrip(legend, Modifier.fillMaxWidth().padding(top = 4.dp).height(14.dp), even = key.rat == null)
        Row {
            Text(trim(legend.bottom), style = TableNumber, color = colors.mutedForeground)
            Spacer(Modifier.weight(1f))
            Text(trim(legend.top), style = TableNumber, color = colors.mutedForeground)
        }
    }
    val last = legend.colors.size
    for (index in 0..last) {
        BoundRow(legend.bounds[index], key.unit) { ask = LegendAsk.Bound(index) }
        if (index < last) {
            RangeRow(
                legend.colors[index],
                canMerge = index < last - 1,
                onSplit = { ask = LegendAsk.Split(index) },
                onPaint = { ask = LegendAsk.Paint(index) },
                onMerge = { onChange(legend.merge(index)) },
            )
        }
    }
    Spacer(Modifier.height(16.dp))

    when (val shown = ask) {
        is LegendAsk.Bound -> {
            val above = legend.bounds.getOrNull(shown.index - 1)
            val below = legend.bounds.getOrNull(shown.index + 1)
            val title = when (shown.index) {
                0 -> stringResource(R.string.legend_top)
                last -> stringResource(R.string.legend_bottom)
                else -> stringResource(R.string.legend_bound)
            }
            val description = when {
                above != null && below != null -> stringResource(R.string.legend_between, trim(below), trim(above))
                below != null -> stringResource(R.string.legend_above, trim(below))
                else -> stringResource(R.string.legend_below, trim(above ?: 0.0))
            }
            NumberDialog(title, description, legend.bounds[shown.index], { value -> (above == null || value < above) && (below == null || value > below) }, { value ->
                onChange(legend.withBound(shown.index, value))
                ask = null
            }) { ask = null }
        }
        is LegendAsk.Split -> {
            val upper = legend.bounds[shown.range]
            val lower = legend.bounds[shown.range + 1]
            val middle = (upper + lower) / 2
            NumberDialog(
                stringResource(R.string.legend_split), stringResource(R.string.legend_split_description, trim(lower), trim(upper)),
                if (middle % 1.0 == 0.0 || upper - lower < 2) middle else kotlin.math.round(middle), { value -> value < upper && value > lower }, { value ->
                    onChange(legend.split(shown.range, value))
                    ask = null
                },
            ) { ask = null }
        }
        is LegendAsk.Paint -> ColorDialog(
            stringResource(R.string.legend_color, trim(legend.bounds[shown.range + 1]), trim(legend.bounds[shown.range])),
            legend.colors[shown.range],
            { color ->
                onChange(legend.withColor(shown.range, color))
                ask = null
            },
        ) { ask = null }
        null -> Unit
    }
}

@Composable
private fun BoundRow(value: Double, unit: String, onClick: () -> Unit) {
    val colors = appColors
    Box(Modifier.fillMaxWidth().padding(vertical = 1.dp), contentAlignment = Alignment.Center) {
        Row(
            Modifier.pressable(onClick, shape = RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(trim(value), style = TableNumber, color = colors.foreground)
            Text(unit, style = AppType.px11, color = colors.mutedForeground)
            AppIcon(R.drawable.ic_edit, tint = colors.mutedForeground, size = 12.dp)
        }
    }
}

@Composable
private fun RangeRow(color: Color, canMerge: Boolean, onSplit: () -> Unit, onPaint: () -> Unit, onMerge: () -> Unit) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        SheetIcon(R.drawable.ic_add_circle, stringResource(R.string.legend_add), onSplit)
        Box(
            Modifier.width(120.dp).height(26.dp).pressable(onPaint, shape = RoundedCornerShape(6.dp), pressedScale = 0.96f).background(color)
                .border(1.dp, colors.foreground.copy(alpha = 0.12f), RoundedCornerShape(6.dp)),
        )
        if (canMerge) SheetIcon(R.drawable.ic_delete, stringResource(R.string.legend_remove), onMerge) else Spacer(Modifier.size(36.dp))
    }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.4f))
}

/** An empty field means [initial] (shown as the placeholder), so a split can take the middle at once. */
@Composable
private fun NumberDialog(title: String, description: String, initial: Double, valid: (Double) -> Boolean, onDone: (Double) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val value = if (text.isBlank()) initial else text.trim().replace(',', '.').replace('−', '-').toDoubleOrNull()
    val ok = value != null && valid(value)
    SetDialog(title, description, onDismiss, footer = {
        SetButton(stringResource(R.string.legend_save), { if (ok) onDone(value!!) }, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY, enabled = ok)
        SetButton(stringResource(R.string.legend_cancel), onDismiss, Modifier.fillMaxWidth())
    }) {
        SetInput(
            text, { text = it }, autoFocus = true, onAction = { if (ok) onDone(value!!) },
            placeholder = trim(initial).replace('−', '-'), keyboardType = KeyboardType.Number,
        )
        if (!ok) FieldError(stringResource(R.string.legend_invalid))
    }
}

@Composable
internal fun ColorDialog(title: String, current: Color, onDone: (Color) -> Unit, onDismiss: () -> Unit) {
    val colors = appColors
    var picked by remember { mutableStateOf(current) }
    var hex by remember { mutableStateOf(Legends.hex(current)) }
    // The shades' base: a palette colour or typed hex, not a tapped shade, so the ramp stays put.
    var family by remember { mutableStateOf(current) }
    SetDialog(title, null, onDismiss, footer = {
        SetButton(stringResource(R.string.legend_save), { onDone(picked) }, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY)
        SetButton(stringResource(R.string.legend_cancel), onDismiss, Modifier.fillMaxWidth())
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (row in PALETTE.chunked(6)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (swatch in row) {
                        val chosen = swatch == picked
                        Box(
                            Modifier.weight(1f).aspectRatio(1f).clip(CircleShape).background(swatch)
                                .border(if (chosen) 2.dp else 1.dp, if (chosen) colors.foreground else colors.foreground.copy(alpha = 0.12f), CircleShape)
                                .pressable({
                                    picked = swatch
                                    family = swatch
                                    hex = Legends.hex(swatch)
                                }, shape = CircleShape, pressedScale = 0.9f),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (chosen) AppIcon(R.drawable.ic_check, tint = if (swatch.luminance() > 0.5f) Color.Black else Color.White, size = 16.dp)
                        }
                    }
                    repeat(6 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FieldLabel(stringResource(R.string.legend_shades))
            ShadeRamp(family, picked) { shade ->
                picked = shade
                hex = Legends.hex(shade)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FieldLabel(stringResource(R.string.legend_custom_color))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Canvas(Modifier.size(32.dp).clip(RoundedCornerShape(8.dp))) { drawRoundRect(picked, cornerRadius = CornerRadius(8.dp.toPx())) }
                SetInput(hex, { text ->
                    hex = text
                    Legends.parseHex(text)?.let {
                        picked = it
                        family = it
                    }
                }, Modifier.weight(1f), placeholder = "C03030")
            }
            if (Legends.parseHex(hex) == null) FieldError(stringResource(R.string.legend_invalid))
        }
    }
}

/** [of]'s shades from [Oklch.shades]: perceptually even steps, light to dark, keeping the hue (no white or black). */
@Composable
private fun ShadeRamp(of: Color, picked: Color, onPick: (Color) -> Unit) {
    val colors = appColors
    val shades = remember(of) { com.efira.app.core.Oklch.shades(of.toArgb()).map { Color(0xFF000000.toInt() or it) } }
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.fillMaxWidth().height(40.dp).clip(shape).border(1.dp, colors.foreground.copy(alpha = 0.12f), shape),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        shades.forEach { shade ->
            val shown by androidx.compose.animation.animateColorAsState(shade, androidx.compose.animation.core.tween(SHADE_MS), label = "shade")
            Box(
                Modifier.weight(1f).fillMaxHeight().background(shown).pressable({ onPick(shade) }, shape = RectangleShape, pressedScale = 0.92f, wholeTint = true),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.animation.AnimatedVisibility(
                    shade == picked,
                    enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(SHADE_MS)) +
                        androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(SHADE_MS), initialScale = 0.6f),
                    exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(SHADE_MS / 2)),
                ) {
                    AppIcon(R.drawable.ic_check, tint = if (shade.luminance() > 0.5f) Color.Black else Color.White, size = 16.dp)
                }
            }
        }
    }
}

/** Shade colour change and tick animation, ms. */
private const val SHADE_MS = 220

/** The level bars' five steps, then the Material colours (red to grey). */
private val PALETTE: List<Color> = LevelSteps.all + listOf(
    0xFFF44336, 0xFFE91E63, 0xFF9C27B0, 0xFF673AB7, 0xFF3F51B5, 0xFF2196F3, 0xFF03A9F4, 0xFF00BCD4, 0xFF009688, 0xFF4CAF50,
    0xFF8BC34A, 0xFFCDDC39, 0xFFFFEB3B, 0xFFFFC107, 0xFFFF9800, 0xFF795548, 0xFF607D8B, 0xFF9E9E9E, 0xFFFFFFFF,
).map { Color(it) }
