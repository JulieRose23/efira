package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.qc.ActiveLimit
import com.efira.app.modem.qc.ImsStatus
import com.efira.app.modem.sec.ShannonModemInfo
import com.efira.app.ui.components.pressable
import com.efira.app.ui.filters.Reveal
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.util.Locale

/**
 * Shannon modem info (sec/ShannonInfo). Each SIM's IMS state comes from Android's IMS service in a separate read, as it
 * takes ~0.7 s per SIM through the root shell. Read on open and on [refresh]; read-only.
 */
@Composable
internal fun ColumnScope.ShannonModemPart(modem: ModemMonitor, visible: Boolean, refresh: Int) {
    val colors = appColors
    val context = LocalContext.current
    var info by remember { mutableStateOf<ShannonModemInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var all by remember { mutableStateOf(false) }
    var ims by remember { mutableStateOf<List<Pair<Int, ImsStatus?>>?>(null) }
    var limits by remember { mutableStateOf<List<ActiveLimit>>(emptyList()) }
    LaunchedEffect(visible, refresh) {
        if (!visible) return@LaunchedEffect
        error = null
        info = runCatching { modem.shannonInfo() }.getOrElse { error = context.getString(R.string.modem_caps_read_failed, it.message ?: it.javaClass.simpleName); info }
    }
    LaunchedEffect(visible, refresh) {
        if (visible) ims = modem.shannonIms()
    }
    LaunchedEffect(visible, refresh) {
        if (visible && com.efira.app.modem.sec.ShannonNv.pixel) {
            limits = runCatching { modem.shannonLimits() }.getOrDefault(emptyList())
        }
    }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
        if (!com.efira.app.modem.sec.ShannonNv.pixel) {
            Text(stringResource(R.string.shannon_not_pixel), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp))
        }
        error?.let { Problem(it) }
        DeviceLines()
        val read = info
        if (read == null) {
            if (error == null) Text(stringResource(R.string.modem_caps_shannon_reading), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(16.dp))
            return@Column
        }
        CapsHeading(stringResource(R.string.modem_caps_modem))
        CapsLine(stringResource(R.string.shannon_firmware), read.baseband.ifEmpty { "–" })
        read.ril?.let { CapsLine("RIL", it) }
        read.confpack?.let { CapsLine(stringResource(R.string.shannon_confpack), it) }

        CapsHeading(stringResource(R.string.shannon_config_heading))
        if (read.sims.isEmpty()) CapsLine("SIM", "–")
        for (sim in read.sims) {
            val runs = read.config(sim.modemId)
            val matched = read.config(sim.simId)
            val text = buildString {
                append(runs?.let { listOfNotNull(it.carrier, it.name).joinToString(" · ") } ?: sim.modemId?.let { "#$it" } ?: "–")
                if (sim.simId != null && sim.simId != sim.modemId) append(" (" + context.getString(R.string.shannon_config_sim, matched?.name ?: "#${sim.simId}") + ")")
            }
            CapsLine(stringResource(R.string.modem_sim, sim.slot + 1), text)
        }
        Text(stringResource(R.string.shannon_config_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp))

        AnimatedContent(ims, transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(150)) using SizeTransform(clip = false) }, label = "shannon-ims") { shown ->
            Column(Modifier.fillMaxWidth()) {
                if (shown == null) {
                    CapsHeading("IMS")
                    Muted(stringResource(R.string.modem_caps_reading))
                }
                for ((slot, status) in shown.orEmpty()) {
                    CapsHeading(if (shown.orEmpty().size > 1) "IMS · " + stringResource(R.string.modem_sim, slot + 1) else "IMS")
                    if (status != null) ImsLines(status) else Muted(stringResource(R.string.modem_caps_ims_none))
                }
            }
        }

        if (read.temperatures.isNotEmpty()) {
            CapsHeading(stringResource(R.string.shannon_temperatures))
            for (t in read.temperatures) CapsLine(sensorName(t.sensor), String.format(Locale.US, "%.1f °C", t.celsius))
        }

        if (read.configs.isNotEmpty()) {
            Text(
                stringResource(if (all) R.string.shannon_configs_hide else R.string.shannon_configs_show, read.configs.size),
                style = AppType.smMedium, color = colors.primary,
                modifier = Modifier.padding(top = 3.dp).fillMaxWidth().pressable({ all = !all }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 9.dp),
            )
            if (all) {
                val running = read.sims.mapNotNull { it.modemId }.toSet()
                for (config in read.configs) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
                        Text(
                            (if (config.id in running) "▸ " else "") + config.name + (config.carrier?.let { " · $it" } ?: ""),
                            style = AppType.sm, color = if (config.id in running) colors.primary else colors.foreground,
                        )
                        if (config.plmns.isNotEmpty()) {
                            Text(config.plmns.take(8).joinToString(" ") + if (config.plmns.size > 8) " +${config.plmns.size - 8}" else "", style = AppType.monoXs, color = colors.mutedForeground)
                        }
                    }
                }
            }
        }
        Reveal(limits.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                ActiveLimitsSection(
                    limits = limits,
                    titleRes = R.string.shannon_active_limits_title,
                    hintRes = R.string.shannon_active_limits_hint,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** Thermal sensor labels ("cp_on_chip_0" → "Modem, core 0"); radio sensors are named by what they sit on. */
@Composable
private fun sensorName(sensor: String): String = when {
    sensor.startsWith("cp_on_chip_") -> stringResource(R.string.shannon_temp_cp, sensor.removePrefix("cp_on_chip_"))
    sensor == "rfpa_therm" -> stringResource(R.string.shannon_temp_pa)
    sensor.startsWith("rf") -> stringResource(R.string.shannon_temp_rf, sensor.removePrefix("rf").removeSuffix("_therm"))
    else -> sensor
}
