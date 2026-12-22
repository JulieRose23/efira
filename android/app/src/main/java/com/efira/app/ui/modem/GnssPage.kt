package com.efira.app.ui.modem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.GnssState
import com.efira.app.modem.GnssWatch
import com.efira.app.modem.Rat
import com.efira.app.modem.SkyClock
import com.efira.app.modem.ResolvedSim
import com.efira.app.ui.settings.Card
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * GNSS status with jamming and spoofing checks (any phone). Jamming: AGC gain far below this phone's usual, with weak
 * signals. Spoofing: the fix far from the serving site or beyond its timing advance, or GNSS time off network time.
 * The receiver runs only while the page is on screen.
 */
@Composable
internal fun GnssPage(sim: ResolvedSim?, active: Boolean) {
    val colors = appColors
    val context = LocalContext.current
    val watch = remember { GnssWatch(context.applicationContext) }
    val flow = remember(active) { if (active) watch.states() else kotlinx.coroutines.flow.emptyFlow() }
    val state by flow.collectAsStateWithLifecycle(initialValue = null)
    PageHeading("GNSS")
    val now = state
    if (now == null) {
        Text(stringResource(if (active) R.string.gnss_waiting else R.string.gnss_off), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        return
    }
    val signs = signs(now, sim)
    if (signs.isNotEmpty()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).background(colors.amber.copy(alpha = if (colors.isDark) 0.12f else 0.1f), RoundedCornerShape(10.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) { for (sign in signs) Text("· $sign", style = AppType.xs, color = colors.foreground) }
    }
    if (now.bands.isNotEmpty()) {
        Header(listOf(stringResource(R.string.gnss_system) to 1.2f, stringResource(R.string.gnss_band) to 0.6f, stringResource(R.string.gnss_used) to 1f, "C/N0" to 0.9f))
        Card {
            now.bands.forEachIndexed { index, band ->
                if (index > 0) PartLine()
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Value(band.system, 1.2f, ModemInk.value)
                    Value(band.band, 0.6f, ModemInk.value)
                    Value("${band.used} / ${band.seen}", 1f, ModemInk.value)
                    Value(band.cn0?.let { "${it.roundToInt()} dB-Hz" } ?: "–", 0.9f, cn0Ink(band.cn0))
                }
            }
        }
    }
    if (now.gains.isNotEmpty()) {
        Header(listOf(stringResource(R.string.gnss_system) to 1.2f, stringResource(R.string.gnss_band) to 0.6f, "AGC" to 1f, stringResource(R.string.gnss_usual) to 0.9f))
        Card {
            now.gains.forEachIndexed { index, gain ->
                if (index > 0) PartLine()
                val off = gain.usualDb?.let { gain.levelDb - it }
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Value(gain.system, 1.2f, ModemInk.value)
                    Value(gain.band, 0.6f, ModemInk.value)
                    Value(String.format(java.util.Locale.US, "%.1f dB", gain.levelDb), 1f, if (off != null && off < -JAM_DB) colors.amber else ModemInk.value)
                    Value(gain.usualDb?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "–", 0.9f, colors.mutedForeground)
                }
            }
        }
    } else {
        Text(stringResource(R.string.gnss_no_agc), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    }
    now.fix?.let { fix ->
        Text(
            stringResource(R.string.gnss_fix, fix.accuracy.roundToInt(), abs(now.clock?.let { it.ms / 1000 } ?: now.clockGapS ?: 0)),
            style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
    }
    Text(stringResource(R.string.gnss_note), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp))
}

/** Jamming (gain far below usual, weak signals) and spoofing (the cells disagree with the fix) verdicts. */
@Composable
internal fun signs(state: GnssState, sim: ResolvedSim?): List<String> = buildList {
    val strongest = state.bands.mapNotNull { it.cn0 }.maxOrNull()
    val pulled = state.gains.filter { gain -> gain.usualDb?.let { gain.levelDb - it < -JAM_DB } == true }
    if (pulled.isNotEmpty() && (strongest == null || strongest < WEAK_CN0)) {
        add(stringResource(R.string.gnss_jamming, pulled.joinToString(", ") { "${it.system} ${it.band} ${String.format(java.util.Locale.US, "%.0f", it.levelDb - (it.usualDb ?: 0.0))} dB" }))
    }
    val fix = state.fix
    val serving = sim?.primary
    // The serving cell's site from the loaded cell file, when the cell identified itself.
    val station = serving?.file?.takeIf { it.exact }?.site
    if (fix != null && station != null) {
        val metres = GnssWatch.distance(fix.latitude, fix.longitude, station.lat, station.lon)
        val ta = serving.cell.takeIf { it.rat == Rat.LTE }?.timingAdvanceMetres(LocalTaStepM.current)
        when {
            metres > FAR_M -> add(stringResource(R.string.gnss_spoof_far, (metres / 1000).roundToInt()))
            ta != null && metres > ta + TA_MARGIN_M && metres > 3 * ta -> add(stringResource(R.string.gnss_spoof_ta, (metres / 1000).roundToInt(), String.format(java.util.Locale.US, "%.1f", ta / 1000)))
        }
    }
    state.clock?.takeIf { SkyClock.off(it.ms) }?.let { add(stringResource(R.string.gnss_spoof_clock, abs(it.ms / 1000))) }
}

@Composable
private fun Header(columns: List<Pair<String, Float>>) {
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((title, weight) in columns) Text(title, style = AppType.px11, color = appColors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weight))
    }
}

@Composable
private fun RowScope.Value(text: String, weight: Float, ink: Color) {
    Text(text, style = AppType.sm.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight(400)), color = ink, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weight))
}

@Composable
private fun cn0Ink(cn0: Double?): Color = when {
    cn0 == null -> appColors.mutedForeground
    cn0 < WEAK_CN0 -> appColors.amber
    else -> ModemInk.value
}

/** AGC gain this many dB below usual counts as suppressed; signals below [WEAK_CN0] dB-Hz as weak. */
private const val JAM_DB = 6.0
private const val WEAK_CN0 = 30.0

/** A fix farther than [FAR_M] from the serving site, or [TA_MARGIN_M] beyond its timing advance, is suspect. */
private const val FAR_M = 40_000.0
private const val TA_MARGIN_M = 5_000.0
