package com.efira.app.ui.modem

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.ui.filters.Reveal
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/** Why this phone can't restart the modem alone ([ModemMonitor.restartBlock]), read when first shown; null: it can. */
@Composable
internal fun restartBlock(modem: ModemMonitor): String? {
    LaunchedEffect(modem) { modem.checkRestart() }
    return modem.restartBlock.collectAsStateWithLifecycle().value
}

/** Kernel recovery mode label ([ModemMonitor.restartMode]), read when first shown. */
@Composable
internal fun restartMode(modem: ModemMonitor): String? {
    LaunchedEffect(modem) { modem.checkRestart() }
    return modem.restartMode.collectAsStateWithLifecycle().value
}

/** The reason beside a modem restart it disables; slides in once known. */
@Composable
internal fun RestartBlockedLine(reason: String?, modifier: Modifier = Modifier) {
    // The last reason, kept while the line slides out.
    val last = remember { arrayOfNulls<String>(1) }
    if (reason != null) last[0] = reason
    Reveal(reason != null, modifier) {
        Text(stringResource(R.string.modem_restart_blocked, reason ?: last[0].orEmpty()), style = AppType.xs, color = appColors.amber)
    }
}
