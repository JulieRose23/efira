package com.efira.app.ui.modem

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.efira.app.R
import com.efira.app.modem.PlmnNames
import com.efira.app.modem.qc.CaComboSet
import com.efira.app.modem.qc.ImsStatus
import com.efira.app.modem.qc.ModemDetails
import com.efira.app.modem.qc.RfFrontEnd
import com.efira.app.modem.qc.RffeDevice
import com.efira.app.modem.qc.SimFiles
import com.efira.app.modem.qc.SimPlmn
import com.efira.app.modem.qc.Suci
import com.efira.app.modem.qc.SuciScheme
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ModemPart(details: ModemDetails?, reading: Boolean, set: CaComboSet?, hardware: Map<String, List<Int>>, onReport: (() -> Unit)? = null) {
    val colors = appColors
    val dms = details?.dms
    DeviceLines()

    CapsHeading(stringResource(R.string.modem_caps_modem))
    when {
        dms != null -> {
            listOfNotNull(dms.manufacturer, dms.model?.takeIf { it != "0" }).joinToString(" ").ifEmpty { null }?.let { CapsLine(stringResource(R.string.modem_caps_maker), it) }
            dms.firmware?.let { CapsLine(stringResource(R.string.modem_caps_firmware), it) }
            dms.revision?.takeIf { it != dms.firmware }?.let { CapsLine(stringResource(R.string.modem_caps_revision), it) }
            if (dms.radios.isNotEmpty()) CapsLine(stringResource(R.string.modem_caps_radios), dms.radios.joinToString(", "))
            dms.dataCapability?.let { CapsLine(stringResource(R.string.modem_caps_voice_data), dataCapability(it)) }
            dms.operatingMode?.let { CapsLine(stringResource(R.string.modem_caps_mode), operatingMode(it)) }
            details.diagLicense?.let {
                StatusLine(
                    stringResource(R.string.modem_caps_diag_license),
                    stringResource(if (it) R.string.modem_caps_diag_license_installed else R.string.modem_caps_diag_license_none),
                    if (it) LevelSteps.excellent else colors.mutedForeground,
                )
            }
            val others = dms.images.filter { it.first != "MPSS" }
            if (others.isNotEmpty()) {
                var open by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.modem_caps_images), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.width(104.dp))
                    ToggleButton(stringResource(if (open) R.string.modem_caps_hide else R.string.modem_caps_show_n, others.size), { open = !open }, height = 28.dp)
                }
                AnimatedVisibility(open, enter = UNFOLD, exit = FOLD) {
                    Column { for ((name, build) in others) CapsLine(name, build) }
                }
            }
        }
        reading -> Muted(stringResource(R.string.modem_caps_reading))
        else -> Muted(stringResource(R.string.modem_caps_no_answer))
    }

    val bands = listOf("LTE" to hardware["lte"].orEmpty().map { "B$it" }, "NR" to hardware["nr"].orEmpty().map { "n$it" },
        "WCDMA" to hardware["wcdma"].orEmpty().map { "B$it" }, "GSM" to hardware["gsm"].orEmpty().map { "$it" })
        .filter { it.second.isNotEmpty() }
    if (bands.isNotEmpty()) {
        CapsHeading(stringResource(R.string.modem_caps_bands))
        for ((title, list) in bands) CapsLine(title, list.joinToString(" "))
    }
    details?.rfFrontEnd?.let { RfFrontEndSection(it, onReport) }
    details?.policy?.let { PolicySection(it) }

    CapsHeading("IMS")
    val ims = details?.ims
    when {
        ims != null -> ImsLines(ims)
        reading -> Muted(stringResource(R.string.modem_caps_reading))
        else -> Muted(stringResource(R.string.modem_caps_ims_none))
    }

    details?.limits?.let { TxLimitsSection(it) }
    if (set != null && !set.empty) CombosSummary(set)
    Spacer(Modifier.height(16.dp))
}

@Composable
internal fun DeviceLines() {
    CapsHeading(stringResource(R.string.modem_caps_device))
    CapsLine(stringResource(R.string.modem_caps_phone), "${Build.MANUFACTURER} ${Build.MODEL}")
    if (Build.VERSION.SDK_INT >= 31) CapsLine("SoC", listOf(Build.SOC_MANUFACTURER, Build.SOC_MODEL).filter { it.isNotEmpty() && it != Build.UNKNOWN }.joinToString(" "))
    CapsLine("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    System.getProperty("os.version")?.let { CapsLine(stringResource(R.string.modem_caps_kernel), it) }
}

/**
 * RF front end: the RF card (and mmWave card), RF init status from the modem's own report, the transceiver, and the
 * chips from the modem's RF configuration with their roles (RfFrontEnds). [onReport] opens the report itself in EFS.
 */
@Composable
private fun RfFrontEndSection(frontEnd: RfFrontEnd, onReport: (() -> Unit)?) {
    val report = frontEnd.report
    CapsHeading(stringResource(R.string.modem_caps_rffe))
    CapsLine(stringResource(R.string.modem_caps_rffe_card), "${frontEnd.card}")
    report?.mmWaveCard?.let { CapsLine(stringResource(R.string.modem_caps_rffe_mmwave), "$it") }
    frontEnd.platform?.let { CapsLine(stringResource(R.string.modem_caps_rffe_platform), "$it") }
    frontEnd.board?.let { CapsLine(stringResource(R.string.modem_caps_rffe_board), "$it") }
    if (report != null && report.toldStart) {
        val failed = report.failures
        StatusLine(
            stringResource(R.string.modem_caps_rffe_startup),
            if (failed.isEmpty()) stringResource(R.string.modem_caps_rffe_started) else stringResource(R.string.modem_caps_rffe_failed, failed.joinToString(", ")),
            if (failed.isEmpty()) LevelSteps.excellent else LevelSteps.bad,
        )
    }
    val transceivers = frontEnd.transceivers
    if (transceivers.isNotEmpty()) CapsLine(stringResource(R.string.modem_caps_rffe_transceiver), transceivers.joinToString(", "))
    if (frontEnd.devices.isEmpty()) {
        if (report == null) Muted(stringResource(R.string.modem_caps_rffe_none))
    } else {
        var open by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.modem_caps_rffe_chips), style = AppType.smMedium, color = appColors.foreground, modifier = Modifier.width(104.dp))
            ToggleButton(stringResource(if (open) R.string.modem_caps_hide else R.string.modem_caps_show_n, frontEnd.devices.size), { open = !open }, height = 28.dp)
        }
        AnimatedVisibility(open, enter = UNFOLD, exit = FOLD) {
            Column { for (device in frontEnd.devices) RffeLine(device, report?.roles(device.maker, device.product).orEmpty()) }
        }
    }
    if (report != null && onReport != null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.modem_caps_rffe_report), style = AppType.smMedium, color = appColors.foreground, modifier = Modifier.width(104.dp))
            AppButton(stringResource(R.string.modem_caps_rffe_open), onReport, kind = ButtonKind.GHOST, height = 28.dp)
        }
    }
}

@Composable
private fun RffeLine(device: RffeDevice, roles: List<String>) {
    val colors = appColors
    val chip = device.chip ?: if (device.qlink) stringResource(R.string.modem_caps_rffe_transceiver) else stringResource(R.string.modem_caps_rffe_chip, "%04x".format(device.product))
    val place = if (device.qlink) {
        "QLink · bus %02x".format(device.bus)
    } else {
        listOfNotNull(device.revision?.let { "rev %02x".format(it) }, "bus %02x".format(device.bus), device.usid?.let { "USID %x".format(it) }).joinToString(" · ")
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
        Column(Modifier.width(104.dp)) {
            Text(device.makerName ?: stringResource(R.string.modem_caps_rffe_maker), style = AppType.smMedium, color = colors.foreground)
            Text("%04x:%04x".format(device.maker, device.product), style = AppType.monoXs, color = colors.mutedForeground)
        }
        Column(Modifier.weight(1f)) {
            Text(
                buildAnnotatedString {
                    append(chip)
                    if (roles.isNotEmpty() && !device.qlink) withStyle(SpanStyle(color = colors.mutedForeground)) { append(" · " + roles.joinToString(", ")) }
                },
                style = AppType.sm, color = colors.foreground,
            )
            Text(place, style = AppType.monoXs, color = colors.mutedForeground)
        }
    }
}

@Composable
internal fun ImsLines(ims: ImsStatus) {
    val colors = appColors
    val registration = when (ims.registration) {
        0 -> stringResource(R.string.modem_caps_ims_unregistered)
        1 -> stringResource(R.string.modem_caps_ims_registering)
        2 -> stringResource(R.string.modem_caps_ims_registered)
        3 -> stringResource(R.string.modem_caps_ims_limited)
        else -> "—"
    }
    val over = ims.technology?.takeIf { ims.registration == 2 || ims.registration == 3 }?.let { technology(it) }
    CapsLine(stringResource(R.string.modem_caps_ims_registration), listOfNotNull(registration, over).joinToString(" · "))
    ims.errorCode?.takeIf { it != 0 }?.let { CapsLine(stringResource(R.string.modem_caps_ims_error), "$it") }
    for (service in ims.services) {
        // Voice over the mobile network is VoLTE (or VoNR); over Wi-Fi, VoWiFi.
        val name = when (service.name) {
            "Voice" -> when {
                service.status == 0 -> "VoLTE / VoNR"
                service.technology == 0 || service.technology == ImsStatus.TECH_EPDG -> "VoWiFi"
                service.technology == ImsStatus.TECH_LTE -> "VoLTE"
                service.technology == ImsStatus.TECH_NR -> "VoNR"
                else -> "VoLTE / VoNR"
            }
            "SMS" -> "SMS over IMS"
            "Video" -> stringResource(R.string.modem_caps_ims_video)
            "UT" -> stringResource(R.string.modem_caps_ims_ut)
            else -> service.name
        }
        val ink = when (service.status) {
            2 -> LevelSteps.excellent
            1 -> LevelSteps.fair
            else -> colors.mutedForeground
        }
        val status = when (service.status) {
            2 -> stringResource(R.string.modem_caps_ims_available)
            1 -> stringResource(R.string.modem_caps_ims_limited_service)
            else -> stringResource(R.string.modem_caps_ims_unavailable)
        }
        val tail = service.technology?.takeIf { service.status != 0 }?.let { " · " + technology(it) }.orEmpty()
        StatusLine(name, status + tail, ink)
    }
}

@Composable
private fun technology(code: Int): String = when (code) {
    0 -> "Wi-Fi"
    1 -> stringResource(R.string.modem_caps_ims_mobile)
    2 -> "Wi-Fi (ePDG)"
    ImsStatus.TECH_LTE -> "LTE"
    ImsStatus.TECH_NR -> "NR"
    ImsStatus.TECH_CROSS_SIM -> "Cross-SIM"
    else -> "$code"
}

@Composable
private fun dataCapability(code: Int): String = when (code) {
    0 -> stringResource(R.string.modem_caps_data_none)
    1 -> stringResource(R.string.modem_caps_data_cs)
    2 -> stringResource(R.string.modem_caps_data_ps)
    3 -> stringResource(R.string.modem_caps_data_both)
    4 -> stringResource(R.string.modem_caps_data_either)
    else -> "$code"
}

@Composable
private fun operatingMode(code: Int): String = when (code) {
    0 -> stringResource(R.string.modem_caps_mode_online)
    1, 6, 7 -> stringResource(R.string.modem_caps_mode_low_power)
    2 -> "Factory test"
    3 -> "Offline"
    4 -> "Resetting"
    5 -> "Shutting down"
    else -> "$code"
}

@Composable
private fun StatusLine(title: String, value: String, ink: Color) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
        Text(title, style = AppType.smMedium, color = appColors.foreground, modifier = Modifier.width(104.dp))
        Text(value, style = AppType.sm, color = ink, modifier = Modifier.weight(1f))
    }
}

@Composable
internal fun Muted(text: String) {
    Text(text, style = AppType.sm, color = appColors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp))
}

/**
 * SIM card contents. The ICCID and IMSI identify the subscriber and stay masked until revealed, so screenshots don't
 * leak them; the IMSI's network code always shows.
 */
@Composable
internal fun SimPart(sim: SimFiles?, reading: Boolean, scroll: ScrollState) {
    val context = LocalContext.current
    // Show the card only once network names are loaded, so they don't pop in after it.
    val names by produceState(PlmnNames.ready, context) {
        if (value == null) value = withContext(Dispatchers.IO) { PlmnNames.of(context) }
    }
    // Decode the card's flags off the main thread; otherwise the collapsed part of a 75-network list decodes them
    // while expanding.
    LaunchedEffect(sim, names) {
        val table = names ?: return@LaunchedEffect
        val card = sim ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            for (plmn in card.oplmn + card.ehplmn + card.fplmn + listOfNotNull(card.home)) table.country(plmn.mcc)?.let { CountryFlags.of(context, it) }
        }
    }
    // A new reading updates rows in place; only the loading state and the card cross-fade.
    AnimatedContent(sim?.takeIf { names != null }, contentKey = { it == null }, transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(150)) using SizeTransform(clip = false) }, label = "sim-part") { card ->
        Column(Modifier.fillMaxWidth()) {
            if (card == null) {
                Spacer(Modifier.height(8.dp))
                Muted(stringResource(if (reading || sim != null) R.string.modem_caps_reading else R.string.modem_caps_sim_none))
                Spacer(Modifier.height(16.dp))
            } else {
                SimCard(card, names, scroll)
            }
        }
    }
}

/** A card network: its code, then flag, country and network name ([PlmnNames]) over [detail]. */
@Composable
private fun PlmnLine(title: String, plmn: SimPlmn, names: PlmnNames?, detail: String? = null) {
    val colors = appColors
    val context = LocalContext.current
    val described = names?.describe(plmn.mcc, plmn.mnc)
    val iso = names?.country(plmn.mcc)
    val flag = remember(iso) { iso?.let { CountryFlags.of(context, it) } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
        Text(title, style = AppType.smMedium, color = colors.foreground, modifier = Modifier.width(104.dp))
        Column(Modifier.weight(1f)) {
            if (described != null && flag != null) {
                val text = buildAnnotatedString {
                    // The country name follows, so the flag needs no content description.
                    appendInlineContent(FLAG, " ")
                    append(" ")
                    append(described)
                }
                val inline = mapOf(
                    FLAG to InlineTextContent(Placeholder(18.sp, 13.5.sp, PlaceholderVerticalAlign.TextCenter)) {
                        Image(flag, null, Modifier.fillMaxSize().clip(FLAG_SHAPE).border(Dp.Hairline, colors.border, FLAG_SHAPE), contentScale = ContentScale.FillBounds)
                    },
                )
                Text(text, style = AppType.sm, color = colors.foreground, inlineContent = inline)
            } else {
                Text(described ?: detail ?: "–", style = AppType.sm, color = colors.foreground)
            }
            if (described != null && !detail.isNullOrEmpty()) Text(detail, style = AppType.xs, color = colors.mutedForeground)
        }
    }
}

private const val FLAG = "flag"
private val FLAG_SHAPE = RoundedCornerShape(2.5.dp)

/** Flat flags from assets/flags (tools/flag_images.py, 64×48 WebP, ~0.6 KB each), decoded once each. */
private object CountryFlags {
    private val decoded = HashMap<String, ImageBitmap?>()

    fun of(context: Context, iso: String): ImageBitmap? = synchronized(decoded) {
        decoded.getOrPut(iso) {
            runCatching { context.assets.open("flags/$iso.webp").use { BitmapFactory.decodeStream(it)?.asImageBitmap() } }.getOrNull()
        }
    }
}

@Composable
private fun SimCard(sim: SimFiles, names: PlmnNames?, scroll: ScrollState) {
    val colors = appColors
    var shown by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.modem_caps_sim_card), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
        AppButton(stringResource(if (shown) R.string.modem_caps_hide_ids else R.string.modem_caps_show_ids), { shown = !shown }, kind = ButtonKind.GHOST, height = 28.dp)
    }
    sim.atr?.let { CapsLine("ATR", it.chunked(2).joinToString(" ")) }
    sim.iccid?.let { CapsLine("ICCID", if (shown) it.chunked(4).joinToString(" ") else masked(it, 6, 1)) }
    for (app in sim.apps) CapsLine(app.kind ?: app.label ?: "AID", listOfNotNull(app.label?.takeIf { it != app.kind }, app.aid.uppercase()).joinToString(" · "))

    CapsHeading(stringResource(R.string.modem_caps_sim_subscription))
    val home = sim.home
    sim.imsi?.let { imsi ->
        // MCC and MNC shown apart from the subscriber number, which stays hidden until revealed.
        val code = home?.let { 3 + it.mnc.length } ?: 5
        val msin = imsi.drop(code)
        CapsLine("IMSI", "${imsi.take(3)} ${imsi.substring(3, code)} " + if (shown) msin else "•".repeat(msin.length))
    }
    home?.let { PlmnLine(stringResource(R.string.modem_caps_sim_home), it, names, "MCC ${it.mcc} · MNC ${it.mnc}") }
    sim.spn?.let { CapsLine("SPN", it) }
    sim.suci?.let { SuciLine(sim, it) }
    if (sim.ehplmn.isNotEmpty()) {
        CapsHeading("EHPLMN")
        for (plmn in sim.ehplmn.byCountry(names)) PlmnLine(plmn.toString(), plmn, names)
    }
    // Sorted by country, not the card's priority order.
    val oplmn = remember(sim.oplmn, names) { sim.oplmn.byCountry(names) }
    if (oplmn.isNotEmpty()) {
        CapsHeading(stringResource(R.string.modem_caps_sim_oplmn, oplmn.size))
        for (plmn in oplmn.take(OPLMN_SHOWN)) PlmnLine(plmn.toString(), plmn, names, plmn.technologies.joinToString(" "))
        if (oplmn.size > OPLMN_SHOWN) {
            var open by remember { mutableStateOf(false) }
            val last = remember { IntArray(1) }
            // On collapse, scroll back by the removed height so the button stays under the finger; otherwise the page
            // keeps its offset and the button ends up off the top. Measured around AnimatedVisibility, not on it: it
            // exits with its last few pixels still laid out (8 px on an X52), and missing those makes the button jump.
            Box(
                Modifier.layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    val gone = last[0] - placeable.height
                    if (!open && gone > 0) scroll.dispatchRawDelta(-gone.toFloat())
                    last[0] = placeable.height
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                },
            ) {
                AnimatedVisibility(open, enter = UNFOLD, exit = FOLD) {
                    Column { for (plmn in oplmn.drop(OPLMN_SHOWN)) PlmnLine(plmn.toString(), plmn, names, plmn.technologies.joinToString(" ")) }
                }
            }
            ToggleButton(
                if (open) stringResource(R.string.modem_caps_hide) else stringResource(R.string.modem_caps_sim_more, oplmn.size - OPLMN_SHOWN),
                { open = !open },
            )
        }
    }
    if (sim.fplmn.isNotEmpty()) {
        CapsHeading("FPLMN")
        for (plmn in sim.fplmn.byCountry(names)) PlmnLine(plmn.toString(), plmn, names)
    }

    // EF.ECC: the card's name for each number and the service category the call carries.
    if (sim.emergency.isNotEmpty()) {
        CapsHeading(stringResource(R.string.modem_caps_sim_emergency))
        val none = stringResource(R.string.modem_caps_sim_emergency_none)
        for (code in sim.emergency) {
            val services = code.services.joinToString(", ").replaceFirstChar { it.uppercase() }.ifEmpty { null }
            CapsLine(code.number, listOfNotNull(code.label, services ?: none.takeIf { code.category != null }).joinToString(" · ").ifEmpty { "–" })
        }
    }

    // Where the card says the SIM last registered: temporary identity, area and status, per domain.
    if (sim.locations.isNotEmpty()) {
        CapsHeading(stringResource(R.string.modem_caps_sim_locations))
        for (location in sim.locations) {
            val name = when (location.domain) {
                "CS" -> "TMSI"
                "PS" -> "P-TMSI"
                "EPS" -> "GUTI"
                else -> "5G-GUTI"
            }
            location.identity?.let { CapsLine(name, it) }
            CapsLine(location.domain, listOfNotNull(location.area, location.status).joinToString(" · "))
        }
    }

    if (sim.services.isNotEmpty()) {
        CapsHeading(stringResource(R.string.modem_caps_sim_services, sim.services.size))
        var open by remember { mutableStateOf(false) }
        // The most telling services: IMS, VoLTE-related, 5G.
        val key = listOf(85, 95, 115, 122, 123, 124, 125, 129)
        for (number in key) {
            val name = SimFiles.SERVICE_NAMES[number] ?: continue
            StatusLine("№$number", name, if (number in sim.services) LevelSteps.excellent else colors.mutedForeground)
        }
        ToggleButton(stringResource(if (open) R.string.modem_caps_hide else R.string.modem_caps_show_n, sim.services.size), { open = !open })
        AnimatedVisibility(open, enter = UNFOLD, exit = FOLD) {
            Column(Modifier.padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                for (number in sim.services.sorted()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
                        Text("$number", style = AppType.monoXs, color = colors.mutedForeground, textAlign = TextAlign.End, modifier = Modifier.width(28.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(SimFiles.SERVICE_NAMES[number] ?: "—", style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(16.dp))
}

/**
 * Who conceals the subscriber number in 5G registration, amber when it goes out in the clear; below, the card's schemes
 * in priority order and the routing indicator, when the card let them be read.
 */
@Composable
private fun SuciLine(sim: SimFiles, suci: Suci) {
    val colors = appColors
    val concealed = sim.suciConcealed
    val value = stringResource(
        when {
            suci == Suci.OFF -> R.string.modem_caps_sim_suci_off
            concealed == false -> R.string.modem_caps_sim_suci_null
            suci == Suci.BY_SIM -> R.string.modem_caps_sim_suci_sim
            else -> R.string.modem_caps_sim_suci_phone
        },
    )
    // With service 125 the operator has the card conceal it; its file is usually withheld from the phone then, and a card
    // that answers no GET IDENTITY leaves the scheme unknown.
    val ink = when {
        concealed == false -> colors.amber
        concealed == true || suci == Suci.BY_SIM -> LevelSteps.excellent
        else -> colors.foreground
    }
    // The scheme the card used when asked, else its file: the phone takes the first scheme it supports, shown in full,
    // the fallbacks by name.
    val schemes = (sim.cardSuci?.let { listOf(it) } ?: sim.suciSchemes)?.takeIf { suci != Suci.OFF && it.isNotEmpty() }?.let { list ->
        val first = list.first()
        val head = when (first.scheme) {
            SuciScheme.PROFILE_A -> "Profile A (X25519)"
            SuciScheme.PROFILE_B -> "Profile B (P-256)"
            else -> suciSchemeName(first.scheme)
        } + (first.key?.let { ", key $it" } ?: "")
        if (list.size == 1) head else head + " · then " + list.drop(1).joinToString(", ") { suciSchemeName(it.scheme) }
    }
    val detail = listOfNotNull(schemes, sim.routingIndicator?.takeIf { suci != Suci.OFF }?.let { "routing indicator $it" })
        .joinToString(" · ").replaceFirstChar { it.uppercase() }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
        Text("SUCI", style = AppType.smMedium, color = colors.foreground, modifier = Modifier.width(104.dp))
        Column(Modifier.weight(1f)) {
            Text(value, style = AppType.sm, color = ink)
            if (detail.isNotEmpty()) Text(detail, style = AppType.xs, color = colors.mutedForeground)
        }
    }
}

private fun suciSchemeName(scheme: Int): String = when (scheme) {
    SuciScheme.NULL -> "null scheme"
    SuciScheme.PROFILE_A -> "Profile A"
    SuciScheme.PROFILE_B -> "Profile B"
    in 12..15 -> "operator scheme $scheme"
    else -> "scheme $scheme"
}

/** "8949 22•• ••••": the first [head] and the last [tail] digits, the rest hidden. */
private fun masked(digits: String, head: Int, tail: Int): String =
    digits.mapIndexed { index, c -> if (index < head || index >= digits.length - tail) c else '•' }.joinToString("").chunked(4).joinToString(" ")

private const val OPLMN_SHOWN = 12

/** MCC, then MNC, numerically; a 3-digit MNC after the 2-digit one of the same value ("01" before "010"). */
private val BY_CODE = compareBy<SimPlmn>({ it.mcc.toIntOrNull() ?: Int.MAX_VALUE }, { it.mnc.toIntOrNull() ?: Int.MAX_VALUE }, { it.mnc.length })

/** By country's English name, then [BY_CODE]: a country's MCCs (US 310–316) stay together; unknown MCCs go last. */
private fun List<SimPlmn>.byCountry(names: PlmnNames?): List<SimPlmn> {
    val countries = HashMap<String, String?>()
    fun country(mcc: String) = countries.getOrPut(mcc) { names?.country(mcc)?.let(PlmnNames::countryName) }
    return sortedWith(compareBy<SimPlmn>({ country(it.mcc) == null }, { country(it.mcc) }).then(BY_CODE))
}

/**
 * A ghost button whose label changes sequentially: the old text fades out before the new one fades in. Overlapping
 * fades would blend the two texts into one.
 */
@Composable
private fun ToggleButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, height: androidx.compose.ui.unit.Dp = 30.dp) {
    AnimatedContent(
        text, modifier,
        transitionSpec = { fadeIn(tween(TOGGLE_MS, delayMillis = TOGGLE_OUT_MS)) togetherWith fadeOut(tween(TOGGLE_OUT_MS)) using SizeTransform(clip = false) },
        contentAlignment = Alignment.CenterStart, label = "toggle",
    ) { words -> AppButton(words, onClick, kind = ButtonKind.GHOST, height = height) }
}

private const val TOGGLE_OUT_MS = 90
private const val TOGGLE_MS = 150
private const val FOLD_MS = 260
private val UNFOLD = expandVertically(tween(FOLD_MS), expandFrom = Alignment.Top) + fadeIn(tween(FOLD_MS))
private val FOLD = shrinkVertically(tween(FOLD_MS), shrinkTowards = Alignment.Top) + fadeOut(tween(FOLD_MS))
