package com.efira.app.ui.modem

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.efira.app.ui.settings.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import com.efira.app.R
import com.efira.app.ui.statistics.Hairline
import com.efira.app.modem.CellRole
import com.efira.app.modem.FileMatch
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.FactTone
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.asn1.NamedCell
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.files.FileMark
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import com.efira.app.ui.settings.hideId
import com.efira.app.ui.settings.hideIdsIn

/** A fact's localized text, such as "Handover → B7 · PCI 245". */
internal fun factText(context: Context, fact: MessageFact): String {
    val args = fact.args.map { localUnits(context, it) }.toTypedArray()
    return runCatching { context.getString(fact.kind.text(), *args) }.getOrElse { fact.kind.name }
}

/** Localizes the English units in fact arguments ("90 MHz", "50 Mbps"). */
private fun localUnits(context: Context, arg: String): String = UNIT.replace(arg) { match ->
    val number = match.groupValues[1]
    when (match.groupValues[2]) {
        "MHz" -> context.getString(R.string.modem_mhz, number)
        "Mbps" -> context.getString(R.string.fact_rate_mbps, number)
        else -> context.getString(R.string.fact_rate_kbps, number)
    }
}

private val UNIT = Regex("(\\d+(?:\\.\\d+)?) (MHz|Mbps|Kbps)")

// HideId
/**
 * [factText] as pages write it: cells' identities hidden ([hideIdsIn]), the other party of a call or SMS and the phone's
 * position hidden whole.
 * [stations]: those of the fact's cells, written after them ([withStations]).
 */
internal fun factTextHidingIds(context: Context, fact: MessageFact, stations: List<FileMatch?> = emptyList()): String {
    val shown = if (fact.kind in PARTY) MessageFact(fact.kind, *fact.args.map { hideId(it) }.toTypedArray()) else fact
    val text = factText(context, shown)
    return hideIdsIn(if (stations.all { it == null }) text else withStations(text, fact, stations.map { it?.let(::stationLabelHidingSite) }))
}

/** [stationLabel] for [hideIdsIn], which knows a node by its name; a site's name is hidden here. */
internal fun stationLabelHidingSite(match: FileMatch): String = stationLabel(match).let { if (nodeLabel(match) == null) hideId(it) else it }

/** Facts whose argument is a phone number, a caller's or sender's name, or the phone's position. */
private val PARTY = setOf(FactKind.CALL_OUT, FactKind.CALL_IN, FactKind.SMS_TO, FactKind.SMS_FROM, FactKind.CALLER_NAME, FactKind.POSITION_SENT_AT)

/** Plain information is blue, not grey: grey is easy to skip when scanning the list. */
@Composable
private fun factTint(tone: FactTone): Color {
    val colors = appColors
    return when (tone) {
        FactTone.GOOD -> colors.emerald
        FactTone.BAD -> colors.destructive
        FactTone.WARN -> colors.amber
        FactTone.PLAIN -> colors.brandBlue
    }
}

/** [lines]: two for a text with stations, which one line may not hold. */
@Composable
internal fun FactChip(fact: MessageFact, text: String, lines: Int = 1) {
    val colors = appColors
    val tint = factTint(fact.kind.tone)
    val fill = tint.copy(alpha = if (colors.isDark) 0.2f else 0.13f)
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val path = remember { Path() }
    Text(
        unbroken(text),
        style = AppType.px11,
        color = tint,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layout = it },
        modifier = Modifier
            .drawBehind {
                val r = CHIP_RADIUS.toPx()
                val pad = CHIP_PAD.toPx()
                val laid = layout
                if (laid == null || laid.lineCount <= 1) {
                    val left = laid?.getLineLeft(0)?.coerceIn(0f, size.width) ?: 0f
                    val right = if (laid != null) (laid.getLineRight(0) + 2f * pad).coerceIn(left, size.width) else size.width
                    drawRoundRect(fill, Offset(left, 0f), Size(right - left, size.height), CornerRadius(r, r))
                } else {
                    path.reset()
                    fillLineChipPath(path, snapLineBands(lineBands(laid, pad, size.width, size.height), r), r)
                    drawPath(path, fill)
                }
            }
            .padding(horizontal = CHIP_PAD),
    )
}

private val CHIP_RADIUS = 5.dp
private val CHIP_PAD = 6.dp

/** Horizontal fill span of one wrapped text line in the chip's draw coordinates, px. */
internal data class LineBand(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** Per-line padded bands from [layout], clamped inside `[0, width]` × `[0, height]`. */
private fun lineBands(layout: TextLayoutResult, pad: Float, width: Float, height: Float): List<LineBand> {
    val count = layout.lineCount
    val maxLeft = (width - 2f * pad).coerceAtLeast(0f)
    val out = ArrayList<LineBand>(count)
    var prevBottom = 0f
    for (i in 0 until count) {
        val left = layout.getLineLeft(i).coerceIn(0f, maxLeft)
        val right = (layout.getLineRight(i) + 2f * pad).coerceIn(left, width)
        val top = if (i == 0) 0f else prevBottom
        val bottom = if (i == count - 1) height else layout.getLineBottom(i).coerceIn(top, height)
        out += LineBand(left, top, right, bottom)
        prevBottom = bottom
    }
    return out
}

/**
 * Aligns adjacent line edges that differ by less than `2 * radius`, avoiding a sub-radius notch when two wrapped lines
 * are almost the same width.
 */
internal fun snapLineBands(bands: List<LineBand>, radius: Float): List<LineBand> {
    if (bands.size <= 1 || radius <= 0f) return bands
    val threshold = 2f * radius
    val lefts = FloatArray(bands.size) { bands[it].left }
    val rights = FloatArray(bands.size) { bands[it].right }
    var changed = true
    while (changed) {
        changed = false
        for (i in 0 until bands.lastIndex) {
            if (rights[i] != rights[i + 1] && abs(rights[i] - rights[i + 1]) < threshold) {
                val wider = max(rights[i], rights[i + 1])
                rights[i] = wider
                rights[i + 1] = wider
                changed = true
            }
            if (lefts[i] != lefts[i + 1] && abs(lefts[i] - lefts[i + 1]) < threshold) {
                val wider = min(lefts[i], lefts[i + 1])
                lefts[i] = wider
                lefts[i + 1] = wider
                changed = true
            }
        }
    }
    return List(bands.size) { i -> bands[i].copy(left = lefts[i], right = rights[i]) }
}

/**
 * Traces one closed rounded outline around stacked [bands] (already snapped with [snapLineBands]), with outer corners
 * and concave inner fillets of up to [radius] px where consecutive lines step in or out.
 */
internal fun fillLineChipPath(path: Path, bands: List<LineBand>, radius: Float) {
    if (bands.isEmpty()) return
    val first = bands.first()
    val last = bands.last()
    if (bands.size == 1 || bands.all { it.left == first.left && it.right == first.right }) {
        val r = minOf(radius, (last.bottom - first.top) / 2f, (first.right - first.left) / 2f).coerceAtLeast(0f)
        path.addRoundRect(RoundRect(first.left, first.top, first.right, last.bottom, CornerRadius(r, r)))
        return
    }
    val topR = minOf(radius, (first.bottom - first.top) / 2f, (first.right - first.left) / 2f).coerceAtLeast(0f)
    path.moveTo(first.left + topR, first.top)
    path.arcTo(Rect(first.right - 2f * topR, first.top, first.right, first.top + 2f * topR), -90f, 90f, false)

    for (i in 0 until bands.lastIndex) {
        val cur = bands[i]
        val nxt = bands[i + 1]
        val y = cur.bottom
        if (nxt.right < cur.right) {
            val s = minOf(radius, (cur.bottom - cur.top) / 2f, (nxt.bottom - nxt.top) / 2f, (cur.right - nxt.right) / 2f).coerceAtLeast(0f)
            path.arcTo(Rect(cur.right - 2f * s, y - 2f * s, cur.right, y), 0f, 90f, false)
            path.arcTo(Rect(nxt.right, y, nxt.right + 2f * s, y + 2f * s), -90f, -90f, false)
        } else if (nxt.right > cur.right) {
            val s = minOf(radius, (cur.bottom - cur.top) / 2f, (nxt.bottom - nxt.top) / 2f, (nxt.right - cur.right) / 2f).coerceAtLeast(0f)
            path.arcTo(Rect(cur.right, y - 2f * s, cur.right + 2f * s, y), 180f, -90f, false)
            path.arcTo(Rect(nxt.right - 2f * s, y, nxt.right, y + 2f * s), -90f, 90f, false)
        }
    }

    val botR = minOf(radius, (last.bottom - last.top) / 2f, (last.right - last.left) / 2f).coerceAtLeast(0f)
    path.arcTo(Rect(last.right - 2f * botR, last.bottom - 2f * botR, last.right, last.bottom), 0f, 90f, false)
    path.arcTo(Rect(last.left, last.bottom - 2f * botR, last.left + 2f * botR, last.bottom), 90f, 90f, false)

    for (i in bands.lastIndex downTo 1) {
        val cur = bands[i]
        val prv = bands[i - 1]
        val y = cur.top
        if (prv.left > cur.left) {
            val s = minOf(radius, (cur.bottom - cur.top) / 2f, (prv.bottom - prv.top) / 2f, (prv.left - cur.left) / 2f).coerceAtLeast(0f)
            path.arcTo(Rect(cur.left, y, cur.left + 2f * s, y + 2f * s), 180f, 90f, false)
            path.arcTo(Rect(prv.left - 2f * s, y - 2f * s, prv.left, y), 90f, -90f, false)
        } else if (prv.left < cur.left) {
            val s = minOf(radius, (cur.bottom - cur.top) / 2f, (prv.bottom - prv.top) / 2f, (cur.left - prv.left) / 2f).coerceAtLeast(0f)
            path.arcTo(Rect(cur.left - 2f * s, y, cur.left, y + 2f * s), 0f, -90f, false)
            path.arcTo(Rect(prv.left, y - 2f * s, prv.left + 2f * s, y), 90f, 90f, false)
        }
    }

    path.arcTo(Rect(first.left, first.top, first.left + 2f * topR, first.top + 2f * topR), 180f, 90f, false)
    path.close()
}

/** The facts of a message; under one whose cells are in the cell files, those cells with their [stations]. */
@Composable
internal fun FactsOverview(facts: List<Pair<MessageFact, String>>, stations: List<List<FileMatch?>>, onStation: ((FileMatch) -> Unit)?) {
    val colors = appColors
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)
            .clip(RoundedCornerShape(10.dp)).background(colors.foreground.copy(alpha = 0.05f)),
    ) {
        facts.forEachIndexed { index, (fact, text) ->
            if (index > 0) Hairline(colors.border.copy(alpha = colors.border.alpha * 0.5f))
            val tint = factTint(fact.kind.tone)
            Row(Modifier.fillMaxWidth().padding(horizontal = FACT_SIDE, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FACT_GAP)) {
                Box(Modifier.size(FACT_DOT).background(tint, CircleShape))
                Text(unbroken(text), style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f))
            }
            val found = stations.getOrNull(index).orEmpty()
            if (found.any { it != null }) {
                Column(Modifier.fillMaxWidth().padding(bottom = 5.dp)) {
                    fact.cells.forEachIndexed { at, cell -> FactStation(fact, cell, found.getOrNull(at), onStation) }
                }
            }
        }
    }
}

/** A cell of [fact]: its station, what it is known by, how far it is and its level. A tap opens the station. */
@Composable
private fun FactStation(fact: MessageFact, cell: NamedCell, match: FileMatch?, onStation: ((FileMatch) -> Unit)?) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth()
            .then(if (match != null && onStation != null) Modifier.pressable({ onStation(match) }, shape = RectangleShape, pressedScale = 1f) else Modifier)
            .padding(start = FACT_SIDE + FACT_DOT + FACT_GAP, end = FACT_SIDE, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            if (match != null) FileMark(match.site, size = 16.dp)
            else Box(Modifier.size(4.dp).background(colors.mutedForeground.copy(alpha = 0.5f), CircleShape))
        }
        Column(Modifier.weight(1f)) {
            if (match != null) {
                Text(
                    hideId(match.site.name) + if (match.ambiguous) " ?" else "",
                    style = AppType.smMedium, color = if (match.ambiguous) colors.mutedForeground else colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                hideIdsIn(stationDetails(fact, cell, match) { hideId(it) }.joinToString(" · ")),
                style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            match?.let { distanceText(it) }?.let { Text(it, style = AppType.sm.copy(fontFeatureSettings = "tnum"), color = colors.foreground) }
            cell.level?.let { Text(levelText(it), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground) }
        }
        if (match != null && onStation != null) AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 14.dp)
    }
}

/**
 * "B3", "PCI 429", "eNB 13321/1", "120°": of these, what there is; the band for the cells of CA, each on its own.
 * [hide]: for the cell's own name in the file.
 */
internal fun stationDetails(fact: MessageFact, cell: NamedCell, match: FileMatch?, hide: (String) -> String = { it }): List<String> {
    val known = RadioCell(cell.rat, CellRole.NEIGHBOUR, arfcn = cell.channel.takeIf { it >= 0 }, band = cell.band.takeIf { it >= 0 })
    return listOfNotNull(
        if (fact.kind == FactKind.CA || fact.kind == FactKind.NR_CA) known.bandName else null,
        NamedCell(cell.rat, code = cell.code).named,
        match?.let(::nodeLabel),
        match?.cell?.name?.takeIf { it.isNotEmpty() && it != match.site.name }?.let(hide),
        match?.cell?.azimuth?.takeIf { it >= 0 }?.let { "$it°" },
    )
}

private fun levelText(dbm: Int): String = "$dbm dBm".replace('-', '−')

/** A cell of a fact as a line of text, for copying. */
internal fun stationLine(context: Context, fact: MessageFact, cell: NamedCell, match: FileMatch?): String = (
    listOfNotNull(match?.let { it.site.name + if (it.ambiguous) " ?" else "" }) + stationDetails(fact, cell, match) +
        listOfNotNull(match?.let { distanceText(context, it) }, cell.level?.let(::levelText))
).joinToString(" · ")

private val FACT_SIDE = 12.dp
private val FACT_DOT = 8.dp
private val FACT_GAP = 10.dp

/** [text] that does not break between a cell's name and its number or a number and its unit. */
internal fun unbroken(text: String): String = JOINT.replace(text, "\u00A0")

private val JOINT = Regex("(?<=\\b(?:PCI|PSC|BSIC|eNB|gNB|RNC|CID|CI|NCI|TAC|LAC)) (?=\\S)|(?<=\\d) (?=(?:dBm|dB|MHz|kHz|ms|Mbps|Kbps)\\b)")

@StringRes
private fun FactKind.text(): Int = when (this) {
    FactKind.CELL -> R.string.fact_cell
    FactKind.SHARED_NETWORK -> R.string.fact_shared_network
    FactKind.CELL_BARRED -> R.string.fact_cell_barred
    FactKind.SA_BARRED -> R.string.fact_sa_barred
    FactKind.OPERATOR_ONLY -> R.string.fact_operator_only
    FactKind.OPERATOR_ONLY_FOR -> R.string.fact_operator_only_for
    FactKind.ALSO_BANDS -> R.string.fact_also_bands
    FactKind.PRIVATE_NETWORK -> R.string.fact_private_network
    FactKind.SATELLITE -> R.string.fact_satellite
    FactKind.ICON_5G -> R.string.fact_icon_5g
    FactKind.ICON_5G_FOR -> R.string.fact_icon_5g_for
    FactKind.BARRING_DATA -> R.string.fact_barring_data
    FactKind.BARRING_SIGNALLING -> R.string.fact_barring_signalling
    FactKind.BARRING_VOICE -> R.string.fact_barring_voice
    FactKind.BARRING_VIDEO -> R.string.fact_barring_video
    FactKind.BARRING_EMERGENCY -> R.string.fact_barring_emergency
    FactKind.BARRING_SMS -> R.string.fact_barring_sms
    FactKind.BARRING_ACCESS -> R.string.fact_barring_access
    FactKind.LTE_CARRIERS -> R.string.fact_lte_carriers
    FactKind.NR_CARRIERS -> R.string.fact_nr_carriers
    FactKind.NR_SA -> R.string.fact_nr_sa
    FactKind.UMTS_CARRIERS -> R.string.fact_umts_carriers
    FactKind.GSM_CARRIERS -> R.string.fact_gsm_carriers
    FactKind.CAUSE_DATA -> R.string.fact_cause_data
    FactKind.CAUSE_SIGNALLING -> R.string.fact_cause_signalling
    FactKind.CAUSE_ANSWER -> R.string.fact_cause_answer
    FactKind.CAUSE_VOICE -> R.string.fact_cause_voice
    FactKind.CAUSE_VIDEO -> R.string.fact_cause_video
    FactKind.CAUSE_SMS -> R.string.fact_cause_sms
    FactKind.CAUSE_EMERGENCY -> R.string.fact_cause_emergency
    FactKind.CAUSE_EMERGENCY_FOR -> R.string.fact_cause_emergency_for
    FactKind.CAUSE_PRIORITY -> R.string.fact_cause_priority
    FactKind.CAUSE_DELAY_TOLERANT -> R.string.fact_cause_delay_tolerant
    FactKind.CAUSE_AREA_UPDATE -> R.string.fact_cause_area_update
    FactKind.REJECTED -> R.string.fact_rejected
    FactKind.REJECTED_WAIT -> R.string.fact_rejected_wait
    FactKind.DROP_HANDOVER -> R.string.fact_drop_handover
    FactKind.DROP_RECONFIGURATION -> R.string.fact_drop_reconfiguration
    FactKind.DROP -> R.string.fact_drop
    FactKind.LOST_CELL -> R.string.fact_lost_cell
    FactKind.CIPHERING -> R.string.fact_ciphering
    FactKind.NO_CIPHERING -> R.string.fact_no_ciphering
    FactKind.NO_INTEGRITY -> R.string.fact_no_integrity
    FactKind.REDIRECT -> R.string.fact_redirect
    FactKind.PRIORITIES -> R.string.fact_priorities
    FactKind.LOAD_BALANCING -> R.string.fact_load_balancing
    FactKind.CSFB -> R.string.fact_csfb
    FactKind.INACTIVE -> R.string.fact_inactive
    FactKind.WAIT -> R.string.fact_wait
    FactKind.HANDOVER -> R.string.fact_handover
    FactKind.NR_CELL -> R.string.fact_nr_cell
    FactKind.NR_OFF -> R.string.fact_nr_off
    FactKind.CA, FactKind.CA_RELEASED -> R.string.fact_ca
    FactKind.NR_CA, FactKind.NR_CA_RELEASED -> R.string.fact_nr_ca
    FactKind.LOOK_FOR_NR -> R.string.fact_look_for_nr
    FactKind.NR_LOST_SIGNAL -> R.string.fact_nr_lost_signal
    FactKind.NR_LOST_RACH -> R.string.fact_nr_lost_rach
    FactKind.NR_LOST_RLC -> R.string.fact_nr_lost_rlc
    FactKind.NR_FAILED_SYNC -> R.string.fact_nr_failed_sync
    FactKind.NR_FAILED_CONFIG -> R.string.fact_nr_failed_config
    FactKind.NR_LOST -> R.string.fact_nr_lost
    FactKind.LOST_LEVEL -> R.string.fact_lost_level
    FactKind.LINK_LOST -> R.string.fact_link_lost
    FactKind.VOLTE -> R.string.fact_volte
    FactKind.NO_VOLTE -> R.string.fact_no_volte
    FactKind.NETWORK_NAME -> R.string.fact_network_name
    FactKind.APN -> R.string.fact_apn
    FactKind.AMBR -> R.string.fact_ambr
    FactKind.VOICE_BEARER -> R.string.fact_voice_bearer
    FactKind.VIDEO_BEARER -> R.string.fact_video_bearer
    FactKind.BEARER_QCI -> R.string.fact_bearer_qci
    FactKind.GUARANTEED -> R.string.fact_guaranteed
    FactKind.CSFB_OUT -> R.string.fact_csfb_out
    FactKind.CSFB_IN -> R.string.fact_csfb_in
    FactKind.CSFB_EMERGENCY -> R.string.fact_csfb_emergency
    FactKind.CS_CALL_IN -> R.string.fact_cs_call_in
    FactKind.TAU_PERIODIC -> R.string.fact_tau_periodic
    FactKind.TAU_NEW_AREA -> R.string.fact_tau_new_area
    FactKind.CAPS_CHANGED -> R.string.fact_caps_changed
    FactKind.PERIODIC_UPDATE -> R.string.fact_periodic_update
    FactKind.PERIODIC_UPDATE_HOURS -> R.string.fact_periodic_update_hours
    FactKind.EMERGENCY_IMS -> R.string.fact_emergency_ims
    FactKind.NO_EMERGENCY_IMS -> R.string.fact_no_emergency_ims
    FactKind.EMERGENCY_IMS_LIMITED -> R.string.fact_emergency_ims_limited
    FactKind.ECALL_IMS -> R.string.fact_ecall_ims
    FactKind.EMERGENCY_NUMBERS -> R.string.fact_emergency_numbers
    FactKind.USAGE_VOICE -> R.string.fact_usage_voice
    FactKind.USAGE_DATA -> R.string.fact_usage_data
    FactKind.VOICE_IMS_ONLY -> R.string.fact_voice_ims_only
    FactKind.VOICE_IMS_PREFERRED -> R.string.fact_voice_ims_preferred
    FactKind.VOICE_CS_PREFERRED -> R.string.fact_voice_cs_preferred
    FactKind.VOICE_CS_ONLY -> R.string.fact_voice_cs_only
    FactKind.USER_INTEGRITY -> R.string.fact_user_integrity
    FactKind.USER_NO_CIPHERING -> R.string.fact_user_no_ciphering
    FactKind.NR_OFFERED -> R.string.fact_nr_offered
    FactKind.NR_NOT_OFFERED -> R.string.fact_nr_not_offered
    FactKind.NSA_RESTRICTED -> R.string.fact_nsa_restricted
    FactKind.UL_TX_SWITCH_ON -> R.string.fact_ul_tx_switch_on
    FactKind.UL_TX_SWITCH_ON_AS -> R.string.fact_ul_tx_switch_on_as
    FactKind.LOCATION_ASKED -> R.string.fact_location_asked
    FactKind.POSITION_SENT -> R.string.fact_position_sent
    FactKind.POSITION_SENT_AT -> R.string.fact_position_sent_at
    FactKind.POSITION_MEASURED -> R.string.fact_position_measured
    FactKind.GSM_REDIRECT_FORBIDDEN -> R.string.fact_gsm_redirect_forbidden
    FactKind.TTI_BUNDLING -> R.string.fact_tti_bundling
    FactKind.REGISTRATION -> R.string.fact_registration
    FactKind.DEREGISTER -> R.string.fact_deregister
    FactKind.DEREGISTERED_BY_NETWORK -> R.string.fact_deregistered_by_network
    FactKind.REJECTED_BECAUSE -> R.string.fact_rejected_because
    FactKind.IMSI_ASKED -> R.string.fact_imsi_asked
    FactKind.SUCI_PLAIN -> R.string.fact_suci_plain
    FactKind.AUTH_REJECTED -> R.string.fact_auth_rejected
    FactKind.VONR -> R.string.fact_vonr
    FactKind.NO_VONR -> R.string.fact_no_vonr
    FactKind.SLICES -> R.string.fact_slices
    FactKind.DNN -> R.string.fact_dnn
    FactKind.VOICE_FLOW -> R.string.fact_voice_flow
    FactKind.BEARER_5QI -> R.string.fact_bearer_5qi
    FactKind.CAUSE_REGISTRATION -> R.string.fact_cause_registration
    FactKind.CAUSE_INTER_RAT -> R.string.fact_cause_inter_rat
    FactKind.FROM_LTE -> R.string.fact_from_lte
    FactKind.FROM_NR -> R.string.fact_from_nr
    FactKind.CAUSE_REESTABLISH -> R.string.fact_cause_reestablish
    FactKind.CAUSE_SS -> R.string.fact_cause_ss
    FactKind.RRC_STATE -> R.string.fact_rrc_state
    FactKind.UPLINK_NOISE -> R.string.fact_uplink_noise
    FactKind.HSPA_CELL -> R.string.fact_hspa_cell
    FactKind.UMTS_LINK -> R.string.fact_umts_link
    FactKind.HSDPA -> R.string.fact_hsdpa
    FactKind.HSUPA -> R.string.fact_hsupa
    FactKind.DC_HSDPA -> R.string.fact_dc_hsdpa
    FactKind.SOFT_HANDOVER -> R.string.fact_soft_handover
    FactKind.CS_BEARER -> R.string.fact_cs_bearer
    FactKind.CELL_RESELECTION -> R.string.fact_cell_reselection
    FactKind.BACK_IN_SERVICE -> R.string.fact_back_in_service
    FactKind.CONGESTION -> R.string.fact_congestion
    FactKind.SMS_OUT -> R.string.fact_sms_out
    FactKind.SMS_IN -> R.string.fact_sms_in
    FactKind.SMS_FAILED -> R.string.fact_sms_failed
    FactKind.REESTABLISHED -> R.string.fact_reestablished
    FactKind.REESTABLISH_REJECTED -> R.string.fact_reestablish_rejected
    FactKind.SECURITY_FAILED -> R.string.fact_security_failed
    FactKind.EPS_FALLBACK -> R.string.fact_eps_fallback
    FactKind.IMEI_ASKED -> R.string.fact_imei_asked
    FactKind.IMSI_SENT -> R.string.fact_imsi_sent
    FactKind.IMSI_GIVEN -> R.string.fact_imsi_given
    FactKind.IMEI_GIVEN -> R.string.fact_imei_given
    FactKind.SWITCH_OFF -> R.string.fact_switch_off
    FactKind.DEREGISTERED_BECAUSE -> R.string.fact_deregistered_because
    FactKind.REREGISTER -> R.string.fact_reregister
    FactKind.AUTH_FAILED -> R.string.fact_auth_failed
    FactKind.BEARER_RELEASED -> R.string.fact_bearer_released
    FactKind.SESSION_RELEASED -> R.string.fact_session_released
    FactKind.SESSION_CLOSING -> R.string.fact_session_closing
    FactKind.MEASURES -> R.string.fact_measures
    FactKind.MEASURES_OFF -> R.string.fact_measures_off
    FactKind.MEASURES_OFF_ANY -> R.string.fact_measures_off_any
    FactKind.GAPS_ON -> R.string.fact_gaps_on
    FactKind.GAPS_ON_ANY -> R.string.fact_gaps_on_any
    FactKind.GAPS_OFF -> R.string.fact_gaps_off
    FactKind.MEAS_A1 -> R.string.fact_meas_a1
    FactKind.MEAS_A2 -> R.string.fact_meas_a2
    FactKind.MEAS_A3 -> R.string.fact_meas_a3
    FactKind.MEAS_A4 -> R.string.fact_meas_a4
    FactKind.MEAS_A5 -> R.string.fact_meas_a5
    FactKind.MEAS_A5_ANY -> R.string.fact_meas_a5_any
    FactKind.MEAS_A6 -> R.string.fact_meas_a6
    FactKind.MEAS_B1 -> R.string.fact_meas_b1
    FactKind.MEAS_B1_NR -> R.string.fact_meas_b1_nr
    FactKind.MEAS_B2 -> R.string.fact_meas_b2
    FactKind.MEAS_B2_ANY -> R.string.fact_meas_b2_any
    FactKind.MEAS_IDENTITY -> R.string.fact_meas_identity
    FactKind.MEAS_STRONGEST -> R.string.fact_meas_strongest
    FactKind.MEAS_SERVING -> R.string.fact_meas_serving
    FactKind.MEAS_1A -> R.string.fact_meas_1a
    FactKind.MEAS_1B -> R.string.fact_meas_1b
    FactKind.MEAS_1C -> R.string.fact_meas_1c
    FactKind.MEAS_1D -> R.string.fact_meas_1d
    FactKind.MEAS_1E -> R.string.fact_meas_1e
    FactKind.MEAS_1F -> R.string.fact_meas_1f
    FactKind.MEAS_3C -> R.string.fact_meas_3c
    FactKind.SIGNAL_WEAK -> R.string.fact_signal_weak
    FactKind.SIGNAL_BELOW -> R.string.fact_signal_below
    FactKind.SIGNAL_GOOD -> R.string.fact_signal_good
    FactKind.SIGNAL_ABOVE -> R.string.fact_signal_above
    FactKind.TRAFFIC_ABOVE -> R.string.fact_traffic_above
    FactKind.TRAFFIC_BELOW -> R.string.fact_traffic_below
    FactKind.TRANSMIT_ABOVE -> R.string.fact_transmit_above
    FactKind.TRANSMIT_BELOW -> R.string.fact_transmit_below
    FactKind.TRANSMIT_FULL -> R.string.fact_transmit_full
    FactKind.MEAS -> R.string.fact_meas
    FactKind.REPORT_DROP -> R.string.fact_report_drop
    FactKind.REPORT_HANDOVER_FAILED -> R.string.fact_report_handover_failed
    FactKind.REPORT_RACH -> R.string.fact_report_rach
    FactKind.REPORT_RACH_CONTENTION -> R.string.fact_report_rach_contention
    FactKind.REPORT_CONNECT_FAILED -> R.string.fact_report_connect_failed
    FactKind.REPORT_NEIGHBOUR -> R.string.fact_report_neighbour
    FactKind.REPORT_LOGGED -> R.string.fact_report_logged
    FactKind.REPORT_RACHES -> R.string.fact_report_raches
    FactKind.DRX_ON -> R.string.fact_drx_on
    FactKind.DRX_OFF -> R.string.fact_drx_off
    FactKind.UPLINK_NR -> R.string.fact_uplink_nr
    FactKind.UPLINK_LTE -> R.string.fact_uplink_lte
    FactKind.UPLINK_SPLIT -> R.string.fact_uplink_split
    FactKind.UPLINK_BOTH -> R.string.fact_uplink_both
    FactKind.POWER_LTE -> R.string.fact_power_lte
    FactKind.POWER_NR -> R.string.fact_power_nr
    FactKind.BANDS_ASKED -> R.string.fact_bands_asked
    FactKind.UL_TX_SWITCH_ASKED -> R.string.fact_ul_tx_switch_asked
    FactKind.CAPS_ASKED -> R.string.fact_caps_asked
    FactKind.CARRIERS_ASKED -> R.string.fact_carriers_asked
    FactKind.CARRIERS_ASKED_DOWN -> R.string.fact_carriers_asked_down
    FactKind.SRS_TIME_ASKED -> R.string.fact_srs_time_asked
    FactKind.NR_DC_ASKED -> R.string.fact_nr_dc_asked
    FactKind.ENDC_ONLY_ASKED -> R.string.fact_endc_only_asked
    FactKind.ENDC_OMITTED -> R.string.fact_endc_omitted
    FactKind.SEGMENTS_ALLOWED -> R.string.fact_segments_allowed
    FactKind.CAPS_SENT -> R.string.fact_caps_sent
    FactKind.REPORT_ASKED_RACH -> R.string.fact_report_asked_rach
    FactKind.REPORT_ASKED_DROP -> R.string.fact_report_asked_drop
    FactKind.REPORT_ASKED_CONNECT -> R.string.fact_report_asked_connect
    FactKind.REPORT_ASKED_LOGGED -> R.string.fact_report_asked_logged
    FactKind.REPORT_ASKED_HISTORY -> R.string.fact_report_asked_history
    FactKind.REPORT_WAITING_DROP -> R.string.fact_report_waiting_drop
    FactKind.REPORT_WAITING_CONNECT -> R.string.fact_report_waiting_connect
    FactKind.REPORT_WAITING_LOGGED -> R.string.fact_report_waiting_logged
    FactKind.PAGED -> R.string.fact_paged
    FactKind.PAGED_CS -> R.string.fact_paged_cs
    FactKind.PAGING_IMSI -> R.string.fact_paging_imsi
    FactKind.SYSTEM_INFO_CHANGES -> R.string.fact_system_info_changes
    FactKind.PUBLIC_WARNING -> R.string.fact_public_warning
    FactKind.PUBLIC_WARNING_TEXT -> R.string.fact_public_warning_text
    FactKind.PUBLIC_WARNING_PART -> R.string.fact_public_warning_part
    FactKind.CS_REFUSED -> R.string.fact_cs_refused
    FactKind.SMS_ONLY -> R.string.fact_sms_only
    FactKind.IPV4_ONLY -> R.string.fact_ipv4_only
    FactKind.IPV6_ONLY -> R.string.fact_ipv6_only
    FactKind.EQUIVALENT_NETWORKS -> R.string.fact_equivalent_networks
    FactKind.NETWORK_TIME -> R.string.fact_network_time
    FactKind.REREGISTER_ASKED -> R.string.fact_reregister_asked
    FactKind.SMS_OVER_NAS -> R.string.fact_sms_over_nas
    FactKind.NO_N26 -> R.string.fact_no_n26
    FactKind.SLICES_REJECTED -> R.string.fact_slices_rejected
    FactKind.SESSION_REQUEST -> R.string.fact_session_request
    FactKind.SESSION_NOT_RESUMED -> R.string.fact_session_not_resumed
    FactKind.SESSION_NOT_RESUMED_BECAUSE -> R.string.fact_session_not_resumed_because
    FactKind.RETRY_SECONDS -> R.string.fact_retry_seconds
    FactKind.RETRY -> R.string.fact_retry
    FactKind.RETRY_HOURS -> R.string.fact_retry_hours
    FactKind.RETRY_OFF -> R.string.fact_retry_off
    FactKind.IMS_FLOW -> R.string.fact_ims_flow
    FactKind.UE_POLICY -> R.string.fact_ue_policy
    FactKind.SMS_ACK -> R.string.fact_sms_ack
    FactKind.IMS_UNENCRYPTED -> R.string.fact_ims_unencrypted
    FactKind.IMS_ENCRYPTED -> R.string.fact_ims_encrypted
    FactKind.IMS_CHALLENGE -> R.string.fact_ims_challenge
    FactKind.IMS_ENDED -> R.string.fact_ims_ended
    FactKind.IMS_SUBSCRIBE -> R.string.fact_ims_subscribe
    FactKind.LTE_LINK -> R.string.fact_lte_link
    FactKind.NR_LINK -> R.string.fact_nr_link
    FactKind.SCELL_LINK -> R.string.fact_scell_link
    FactKind.NR_RANK -> R.string.fact_nr_rank
    FactKind.NR_DSS -> R.string.fact_nr_dss
    FactKind.NR_SRS_SWITCHING -> R.string.fact_nr_srs_switching
    FactKind.NR_BWPS -> R.string.fact_nr_bwps
    FactKind.NR_BWPS_FIRST -> R.string.fact_nr_bwps_first
    FactKind.TDD_PATTERN -> R.string.fact_tdd_pattern
    FactKind.REFERENCE_POWER -> R.string.fact_reference_power
    FactKind.REDCAP -> R.string.fact_redcap
    FactKind.SSB_BEAMS -> R.string.fact_ssb_beams
    FactKind.NSA_ONLY -> R.string.fact_nsa_only
    FactKind.NSA_ONLY_FOR -> R.string.fact_nsa_only_for
    FactKind.CAMP_LEVEL -> R.string.fact_camp_level
    FactKind.IDLE_SEARCH -> R.string.fact_idle_search
    FactKind.IDLE_LEAVE -> R.string.fact_idle_leave
    FactKind.CELL_UPLINK_POWER -> R.string.fact_cell_uplink_power
    FactKind.LTE_M -> R.string.fact_lte_m
    FactKind.HIGH_SPEED -> R.string.fact_high_speed
    FactKind.CLOSED_CELL -> R.string.fact_closed_cell
    FactKind.GSM_ABOVE_LTE -> R.string.fact_gsm_above_lte
    FactKind.NO_NEIGHBOURS -> R.string.fact_no_neighbours
    FactKind.OWN_PRIORITY -> R.string.fact_own_priority
    FactKind.PRIORITIES_FOR -> R.string.fact_priorities_for
    FactKind.IMS_BEARER -> R.string.fact_ims_bearer
    FactKind.SMS_TO -> R.string.fact_sms_to
    FactKind.SMS_FROM -> R.string.fact_sms_from
    FactKind.SMS_REPORT -> R.string.fact_sms_report
    FactKind.PACKET_CHANNEL -> R.string.fact_packet_channel
    FactKind.UPLINK_CODING -> R.string.fact_uplink_coding
    FactKind.TIMING_ADVANCE -> R.string.fact_timing_advance
    FactKind.TIMING_ADVANCE_NEAR -> R.string.fact_timing_advance_near
    FactKind.EDGE -> R.string.fact_edge
    FactKind.GPRS_ONLY -> R.string.fact_gprs_only
    FactKind.CELL_CHANNELS -> R.string.fact_cell_channels
    FactKind.HANDOVER_FAILED -> R.string.fact_handover_failed
    FactKind.ASSIGNMENT_FAILED -> R.string.fact_assignment_failed
    FactKind.DATA_SUSPENDED -> R.string.fact_data_suspended
    FactKind.RECONFIGURATION_FAILED -> R.string.fact_reconfiguration_failed
    FactKind.FAST_DORMANCY -> R.string.fact_fast_dormancy
    FactKind.OVERHEATING -> R.string.fact_overheating
    FactKind.POWER_SAVING -> R.string.fact_power_saving
    FactKind.RELEASE_ASKED -> R.string.fact_release_asked
    FactKind.COEXISTENCE -> R.string.fact_coexistence
    FactKind.COUNTER_CHECK -> R.string.fact_counter_check
    FactKind.RESUMED -> R.string.fact_resumed
    FactKind.LOGGED_MEASUREMENTS -> R.string.fact_logged_measurements
    FactKind.SYSTEM_INFO_ASKED -> R.string.fact_system_info_asked
    FactKind.CONDITIONAL_HANDOVER -> R.string.fact_conditional_handover
    FactKind.DEPRIORITISED_CARRIER -> R.string.fact_deprioritised_carrier
    FactKind.DEPRIORITISED_ALL -> R.string.fact_deprioritised_all
    FactKind.IDLE_MEASUREMENTS -> R.string.fact_idle_measurements
    FactKind.VIDEO_CALL -> R.string.fact_video_call
    FactKind.CALL_HOLD -> R.string.fact_call_hold
    FactKind.CALL_FORWARDED -> R.string.fact_call_forwarded
    FactKind.CALL_FORWARDING -> R.string.fact_call_forwarding
    FactKind.CALL_PROGRESS -> R.string.fact_call_progress
    FactKind.CONFERENCE -> R.string.fact_conference
    FactKind.CALL_TRANSFER -> R.string.fact_call_transfer
    FactKind.USSD -> R.string.fact_ussd
    FactKind.VOICEMAIL -> R.string.fact_voicemail
    FactKind.CALL_OUT -> R.string.fact_call_out
    FactKind.CALL_IN -> R.string.fact_call_in
    FactKind.CALL_OUT_ANY -> R.string.fact_call_out_any
    FactKind.CALL_IN_ANY -> R.string.fact_call_in_any
    FactKind.CALL_UPDATE -> R.string.fact_call_update
    FactKind.RINGING -> R.string.fact_ringing
    FactKind.ANSWERED -> R.string.fact_answered
    FactKind.CALL_END -> R.string.fact_call_end
    FactKind.CALL_END_REASON -> R.string.fact_call_end_reason
    FactKind.CALL_CANCEL -> R.string.fact_call_cancel
    FactKind.CALL_CANCEL_REASON -> R.string.fact_call_cancel_reason
    FactKind.CALLER_NAME -> R.string.fact_caller_name
    FactKind.BUSY -> R.string.fact_busy
    FactKind.UNAVAILABLE -> R.string.fact_unavailable
    FactKind.CANCELLED -> R.string.fact_cancelled
    FactKind.DECLINED -> R.string.fact_declined
    FactKind.CALL_FAILED -> R.string.fact_call_failed
    FactKind.CODEC_HD -> R.string.fact_codec_hd
    FactKind.CODEC -> R.string.fact_codec
    FactKind.IMS_REGISTER -> R.string.fact_ims_register
    FactKind.IMS_DEREGISTER -> R.string.fact_ims_deregister
    FactKind.IMS_REGISTERED -> R.string.fact_ims_registered
    FactKind.IMS_REGISTERED_ANY -> R.string.fact_ims_registered_any
    FactKind.IMS_SIGNED_OUT -> R.string.fact_ims_signed_out
    FactKind.IMS_FAILED -> R.string.fact_ims_failed
    FactKind.VIA_NR -> R.string.fact_via_nr
    FactKind.VIA_LTE -> R.string.fact_via_lte
    FactKind.VIA_WIFI -> R.string.fact_via_wifi
    FactKind.SMS_IMS -> R.string.fact_sms_ims
}
