package com.efira.app.ui.modem

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.mtk.MediatekStatus
import kotlinx.coroutines.delay

/** MediaTek modem info (root). Log counters come from the helper (modemd/efira-mtkd.c), polled every second. */
@Composable
internal fun ColumnScope.MediatekModemPart(modem: ModemMonitor) {
    var status by remember { mutableStateOf<MediatekStatus?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            status = modem.mediatekStatus
            delay(1_000)
        }
    }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
        CapsHeading(stringResource(R.string.modem_caps_modem))
        CapsLine("Chip", listOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.takeIf { it.isNotEmpty() && it != Build.UNKNOWN } else null,
            Build.HARDWARE,
        ).distinct().joinToString(" · "))
        CapsLine("Baseband", Build.getRadioVersion()?.takeIf { it.isNotEmpty() } ?: "–")
        // The logging agent's self-description (its reply to the first request).
        status?.hardware?.takeIf { it.isNotEmpty() }?.let { CapsLine("Hardware", it) }
        status?.software?.takeIf { it.isNotEmpty() }?.let { CapsLine("Software", it) }

        // Transmitter temperature, reported with the TX data (Dimensity logs).
        val state by modem.state.collectAsStateWithLifecycle()
        state.sims.firstNotNullOfOrNull { it.sim.diag?.debug?.rfTemperature }?.let {
            CapsHeading(stringResource(R.string.shannon_temperatures))
            CapsLine("RF", "$it °C")
        }

        val read = status
        CapsHeading(stringResource(R.string.mtk_log))
        if (read == null) {
            // No helper answer yet (or no root).
            CapsLine(stringResource(R.string.mtk_log_way), "–")
        } else {
            CapsLine(stringResource(R.string.mtk_log_way), when (read.mode) {
                "monitor" -> "md_monitor"
                "pty" -> "emdlogger → /dev/ttyGS3"
                "wwan" -> "/dev/wwanD0MDLog"
                else -> "–"
            })
            if (read.error.isNotEmpty()) Problem(read.error)
            CapsLine(stringResource(R.string.mtk_log_bytes), bytes(read.bytes) + if (read.rate > 0) " · ${bytes(read.rate)}/s" else "")
            if (read.classic) {
                // No agent (Helio): md_monitor's traps or the classic trace, decoded with the modem's md1_mdmlayout.
                CapsLine("Trace", if (read.mode == "monitor") "md_monitor · md1_mdmlayout" else "classic · md1_mdmlayout")
                CapsLine("Signalling", "${read.signalling}")
                CapsLine("EM", "${read.engineering}")
            } else {
                CapsLine("Frames", "${read.frames}")
                CapsLine("Records", "${read.records} · ICD ${read.codes}")
            }
            if (!read.started) CapsLine(stringResource(R.string.mtk_log_start), "…")
            read.start.takeIf { it.isNotEmpty() }?.let { start -> for (part in start.split("; ")) CapsLine(part.substringBefore(':'), part.substringAfter(": ", "")) }
            CapsLine("AT", read.at.ifEmpty { "–" })
            for ((command, reply) in read.logger) CapsLine(command, reply)
        }
        Spacer(Modifier.height(16.dp))
    }
}

private fun bytes(count: Long): String = when {
    count >= 1 shl 20 -> String.format(java.util.Locale.US, "%.1f MB", count / 1048576.0)
    count >= 1 shl 10 -> String.format(java.util.Locale.US, "%.1f KB", count / 1024.0)
    else -> "$count B"
}
