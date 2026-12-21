package com.efira.app.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
import com.efira.app.modem.Sample
import com.efira.app.modem.log.Timed
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.json.JSONObject
import org.maplibre.android.maps.ImageContent
import org.maplibre.android.maps.ImageStretches
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource

/**
 * Labels beside the modem track: the value the track is coloured by, and DL / UL throughput there (Mbps).
 *
 * A moving phone's label is one reading, the last one on the fix its dot sits on: it says what that dot's colour and a
 * tap on it say. A standing phone (readings within [STOP_METRES] of the first for at least [STOP_MS]) gets one label for
 * the whole stop: the value averaged over the readings that had it, a direction's rate over the time it moved data (idle
 * time between tests weighs nothing), and how long the phone stood there.
 *
 * Which readings are labelled is decided here, not by the map: each label gets the first zoom at which it is at least
 * [SPACING_DP] along the track from the label before it, coarse zooms first. Zooming in only adds labels between those
 * already shown, and a label's numbers never depend on the zoom. Only earlier labels decide, so a recording growing at
 * its end leaves the labels before it as they are.
 *
 * [geoJson] gives one point per label: `z` that zoom; `k` the placement order (coarser first, at one zoom a stop before
 * a moving label); `h` the track direction there (cos 2θ: above 0 east–west, below 0 north–south, 0 standing); `t` when
 * the phone was there (a stop's first reading); the texts `v` the value, `d` / `u` the DL / UL rate, `s` the stop's
 * duration. A text is left out where the label has none.
 */
object TrackLabels {
    /** Minimum rate for a reading to count as moving data; slower is background traffic between tests. */
    const val MOVING_MBPS = 0.1

    /** A reading weighs the time since the previous one, or nothing after a longer gap (as in ShareSummary). */
    private const val GAP_MS = 6_000L

    /**
     * A stop: readings within [STOP_METRES] of its first one (GPS wander of a standing phone) for at least [STOP_MS],
     * none further than [STOP_GAP_MS] apart in time. Walking covers more than that distance in that time.
     */
    private const val STOP_METRES = 15.0
    private const val STOP_MS = 20_000L
    private const val STOP_GAP_MS = 30_000L

    /**
     * Labels' spacing along the track at their zoom (dp: the map's 512 px tiles). The map lays a zoom's labels out at
     * whole zoom levels (tiles), so between them the spacing grows to twice this.
     */
    private const val SPACING_DP = 45.0
    private const val EQUATOR_METRES = 40_075_016.686

    /** Zooms labels are spread over, coarsest first; the map zooms in to 19.5 (MapEngine). Finer readings get none. */
    private const val FIRST_ZOOM = 4
    private const val LAST_ZOOM = 19

    /**
     * Track direction at a fix: the chord from the fix this far before to the one this far after (along the track,
     * within [AXIS_MS]); a chord shorter than [STANDING_METRES] means the phone is standing.
     */
    private const val AXIS_METRES = 25.0
    private const val AXIS_MS = 20_000L
    private const val STANDING_METRES = 5.0

    /** A reading placed on fix [fix]; its value and rates are null where it has none (or they are not labelled). */
    private class Reading(val at: Long, val fix: Int, val number: Double?, val down: Double?, val up: Double?, val weight: Long) {
        val labelled: Boolean get() = number != null || down != null || up != null
    }

    /** A label: one reading's place, or a stop's middle reading's; [stopMs] null for a moving one. */
    private class Label(
        val lat: Double, val lon: Double, val at: Long, val fix: Int, val number: Double?, val down: Double?, val up: Double?,
        val stopMs: Long?, val axis: Double,
    ) {
        var zoom = Int.MAX_VALUE
    }

    /**
     * [value]: the labelled value of a reading (ModemTrack.valueOf), or null for none; [down] / [up]: whether the
     * rates are labelled.
     */
    fun geoJson(
        places: List<Timed<LatLon>>, samples: List<Sample>, value: ((Sample) -> Double?)? = null, down: Boolean = true, up: Boolean = true,
    ): String {
        // Each reading on the fix its dot sits on (ModemTrack.build): the last one before it, or the next one just after.
        val readings = ArrayList<Reading>()
        var fix = 0
        var before = Long.MIN_VALUE
        for (sample in samples) {
            val gap = sample.at - before
            before = sample.at
            while (fix < places.size && places[fix].at <= sample.at) fix++
            val at = when {
                fix > 0 && sample.at - places[fix - 1].at <= ModemTrack.FIX_REACH_MS -> fix - 1
                fix < places.size && places[fix].at - sample.at <= ModemTrack.SAMPLE_REACH_MS -> fix
                else -> continue
            }
            readings += Reading(
                sample.at, at, value?.invoke(sample),
                sample.down?.takeIf { down && it >= MOVING_MBPS }, sample.up?.takeIf { up && it >= MOVING_MBPS },
                if (gap in 1..GAP_MS) gap else 0L,
            )
        }

        val labels = ArrayList<Label>()
        var index = 0
        while (index < readings.size) {
            val end = stopEnd(places, readings, index)
            if (end > index) {
                stop(places, readings, index, end)?.let(labels::add)
                index = end + 1
                continue
            }
            val reading = readings[index++]
            if (!reading.labelled) continue
            // Readings more frequent than fixes share a dot: the later one is drawn on top.
            val last = labels.lastOrNull()
            if (last != null && last.stopMs == null && last.fix == reading.fix) labels.removeAt(labels.size - 1)
            val place = places[reading.fix].value
            labels += Label(place.lat, place.lon, reading.at, reading.fix, reading.number, reading.down, reading.up, null, axisAt(places, reading.fix))
        }
        spread(labels)

        val out = StringBuilder()
        for (label in labels) {
            if (label.zoom > LAST_ZOOM) continue
            if (out.isNotEmpty()) out.append(',')
            out.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""").append(label.lon).append(',').append(label.lat)
            out.append("""]},"properties":{"z":""").append(label.zoom).append(""","k":""").append(label.zoom * 2 + if (label.stopMs == null) 1 else 0)
            out.append(""","h":""").append(Math.round(label.axis * 100) / 100.0).append(""","t":""").append(label.at)
            label.number?.let { out.append(""","v":""").append(JSONObject.quote(valueText(it))) }
            label.down?.let { out.append(""","d":""").append(JSONObject.quote(rateText(it))) }
            label.up?.let { out.append(""","u":""").append(JSONObject.quote(rateText(it))) }
            label.stopMs?.let { out.append(""","s":""").append(JSONObject.quote(durationText(it))) }
            out.append("}}")
        }
        return if (out.isEmpty()) MapEngine.EMPTY else """{"type":"FeatureCollection","features":[$out]}"""
    }

    /** The last reading of the stop starting at [from], or [from] itself when the phone did not stand there. */
    private fun stopEnd(places: List<Timed<LatLon>>, readings: List<Reading>, from: Int): Int {
        val anchor = places[readings[from].fix].value
        var end = from
        while (end + 1 < readings.size) {
            val next = readings[end + 1]
            if (next.at - readings[end].at > STOP_GAP_MS) break
            val place = places[next.fix].value
            if (next.fix != readings[from].fix && Geo.distance(anchor.lat, anchor.lon, place.lat, place.lon) > STOP_METRES) break
            end++
        }
        return if (readings[end].at - readings[from].at >= STOP_MS) end else from
    }

    /** The label of the stop [from]..[to]: its averages at its middle reading's place; null when nothing is labelled. */
    private fun stop(places: List<Timed<LatLon>>, readings: List<Reading>, from: Int, to: Int): Label? {
        var valueTime = 0L
        var valueSum = 0.0
        var downTime = 0L
        var downSum = 0.0
        var upTime = 0L
        var upSum = 0.0
        for (index in from..to) {
            val reading = readings[index]
            val weight = reading.weight
            reading.number?.let {
                valueTime += weight
                valueSum += it * weight
            }
            reading.down?.let {
                downTime += weight
                downSum += it * weight
            }
            reading.up?.let {
                upTime += weight
                upSum += it * weight
            }
        }
        if (valueTime + downTime + upTime == 0L) return null
        val middle = readings[(from + to) / 2]
        val place = places[middle.fix].value
        return Label(
            place.lat, place.lon, readings[from].at, -1,
            if (valueTime > 0) valueSum / valueTime else null, if (downTime > 0) downSum / downTime else null, if (upTime > 0) upSum / upTime else null,
            readings[to].at - readings[from].at, 0.0,
        )
    }

    /**
     * Gives each label its zoom: zoom by zoom, coarse first, a label at least [SPACING_DP] along the track after the
     * label chosen before it is chosen; stops first among themselves, then moving labels between everything chosen.
     */
    private fun spread(labels: List<Label>) {
        if (labels.isEmpty()) return
        val along = DoubleArray(labels.size)
        val shrink = DoubleArray(labels.size) { Math.cos(Math.toRadians(labels[it].lat)) }
        for (index in 1 until labels.size) {
            val a = labels[index - 1]
            val b = labels[index]
            along[index] = along[index - 1] + Geo.distance(a.lat, a.lon, b.lat, b.lon)
        }
        for (zoom in FIRST_ZOOM..LAST_ZOOM) {
            val metresPerDp = EQUATOR_METRES / (512.0 * Math.pow(2.0, zoom.toDouble()))
            for (stops in listOf(true, false)) {
                var chosen = Double.NEGATIVE_INFINITY
                for (index in labels.indices) {
                    val label = labels[index]
                    if (label.zoom <= zoom) {
                        chosen = along[index]
                        continue
                    }
                    if ((label.stopMs != null) != stops) continue
                    if (along[index] - chosen >= SPACING_DP * metresPerDp * shrink[index]) {
                        label.zoom = zoom
                        chosen = along[index]
                    }
                }
            }
        }
    }

    /** A value to one decimal with a true minus ("−95.3"), halves away from zero. */
    internal fun valueText(value: Double): String {
        val tenth = away(value * 10) / 10
        val digits = String.format(java.util.Locale.ROOT, "%.1f", Math.abs(tenth))
        return if (tenth < 0) "−$digits" else digits
    }

    /** A rate in Mbps: whole numbers from 10 up ("245"), one decimal below ("2.4", "2"). */
    internal fun rateText(mbps: Double): String {
        if (mbps >= 10) return away(mbps).toLong().toString()
        val tenth = away(mbps * 10) / 10
        return if (tenth == Math.floor(tenth)) tenth.toLong().toString() else String.format(java.util.Locale.ROOT, "%.1f", tenth)
    }

    /** "1:40", "12:05", "1:02:05". */
    internal fun durationText(ms: Long): String {
        val seconds = ms / 1_000
        val hours = seconds / 3_600
        return if (hours > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60)
        else String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }

    private fun away(value: Double): Double = Math.signum(value) * Math.floor(Math.abs(value) + 0.5)

    /**
     * Cell labels for a track coloured by cell: a point at the middle of each stretch a cell served
     * ([ModemTrackView.runs]); `n` the name ([name]), `c` the colour index in ModemTrack.CELL_COLORS, `k` the reading
     * count (longer stretches win placement), `t` when the phone was there.
     */
    fun cellsJson(runs: List<CellRun>, name: (Long) -> String): String {
        if (runs.isEmpty()) return MapEngine.EMPTY
        val out = StringBuilder("""{"type":"FeatureCollection","features":[""")
        runs.forEachIndexed { index, run ->
            if (index > 0) out.append(',')
            out.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""").append(run.lon).append(',').append(run.lat)
            out.append("""]},"properties":{"n":""").append(JSONObject.quote(name(run.cell)))
            out.append(""","c":""").append(run.index % ModemTrack.CELL_COLORS.size).append(""","k":""").append(run.readings)
            out.append(""","t":""").append(run.at).append("}}")
        }
        return out.append("]}").toString()
    }

    /** cos 2θ of the track direction at fix [index] (θ from east): 1 east–west, −1 north–south, 0 standing/unknown. */
    internal fun axisAt(places: List<Timed<LatLon>>, index: Int): Double {
        val from = reach(places, index, -1)
        val to = reach(places, index, 1)
        if (from == to) return 0.0
        val a = places[from].value
        val b = places[to].value
        val east = (b.lon - a.lon) * Math.cos(Math.toRadians((a.lat + b.lat) / 2))
        val north = b.lat - a.lat
        val square = east * east + north * north
        if (Geo.distance(a.lat, a.lon, b.lat, b.lon) < STANDING_METRES || square == 0.0) return 0.0
        return (east * east - north * north) / square
    }

    /**
     * The fix [AXIS_METRES] along the track from [index] towards [way] (−1 back, 1 ahead), stopping at a gap or jump.
     */
    private fun reach(places: List<Timed<LatLon>>, index: Int, way: Int): Int {
        var at = index
        var walked = 0.0
        while (walked < AXIS_METRES) {
            val next = at + way
            val step = places.getOrNull(next) ?: break
            val here = places[at]
            if (Math.abs(step.at - places[index].at) > AXIS_MS || Math.abs(step.at - here.at) > ModemTrack.GAP_MS) break
            val metres = Geo.distance(here.value.lat, here.value.lon, step.value.lat, step.value.lon)
            if (metres > ModemTrack.GAP_METRES) break
            walked += metres
            at = next
        }
        return at
    }
}

/**
 * Draws [TrackLabels] on the map: each label from its zoom (`z`) on; where labels still overlap, the coarser one stays
 * (`k`). Labels sit off the track: above or below an east–west stretch, left or right of a north–south one. A stop's
 * label ends with "avg" and its duration. A track coloured by cell gets each cell's name at the middle of its stretches
 * instead. The text is in the app's font ([MapGlyphs]).
 *
 * At a past moment (MapEngine.setModemMoment) labels on the track ahead are muted like the track there
 * (ModemTrack.ahead) and yield to the others: they are separate layers ([AHEAD]) underneath.
 */
object TrackLabelLayers {
    /** Label contents: the value in [unit] (null: none), the speeds [down] and [up], the cell names. */
    data class Parts(val unit: String? = null, val down: Boolean = false, val up: Boolean = false, val cells: Boolean = false) {
        val any: Boolean get() = unit != null || down || up
    }

    private const val SOURCE = "modem-labels"
    private const val SOURCE_CELLS = "modem-cell-labels"
    private const val LAYER_ACROSS = "modem-labels-across"
    private const val LAYER_ALONG = "modem-labels-along"
    private const val LAYER_CELLS = "modem-cell-labels"
    private const val PLATE = "modem-label-plate"
    private val LAYERS = listOf(LAYER_ACROSS, LAYER_ALONG)

    /** Layer suffix for the same labels on the track ahead: "modem-labels-across-ahead". */
    private const val AHEAD = "-ahead"
    private const val AHEAD_OPACITY = 0.45f

    /**
     * Direction marks, drawn like the speed test's DirectionMark in its colours (download: Theme.kt's primary, light
     * and dark; upload: violet), [MARK_DP] across.
     */
    private const val DOWN_MARK = "modem-label-down"
    private const val UP_MARK = "modem-label-up"
    private const val DOWN_LIGHT = 0xFF144E77.toInt()
    private const val DOWN_DARK = 0xFF5197C6.toInt()
    private const val UP = 0xFF8B5CF6.toInt()
    private const val MARK_DP = 9.5f

    /** Image name prefix of a cell's coloured dot before its name: "modem-label-cell-3". */
    private const val CELL_DOT = "modem-label-cell-"
    private const val CELL_DOT_DP = 8f
    private const val CELL_DOT_AHEAD = "modem-label-cell-ahead-"

    /**
     * MapLibre puts an inline image's bottom 1 em below the line top (its shaping "aligns bottom of an image to a
     * baseline level": its own baseline, not the font's), which at 12 px is [IMAGE_DROP_DP] below the
     * digits' foot; their middle is [DIGITS_MIDDLE_DP] above it (figures ≈ 0.71 em). Images are drawn that much higher
     * in their bitmaps, over a clear strip, so their middle lines up with the digits' (without it a mark sits ≈ 1.7 dp
     * low).
     */
    private const val IMAGE_DROP_DP = 2.15f
    private const val DIGITS_MIDDLE_DP = 4.3f

    /** A ring with an arrow looks ≈ 0.7 dp higher than a dot of its height, so it is set that much lower. */
    private const val MARK_NUDGE_DP = -0.7f

    /**
     * Tiles of the labels up to this zoom, past the last zoom that gets labels (TrackLabels.LAST_ZOOM), so their filter
     * sees that zoom itself.
     */
    private const val SOURCE_MAX_ZOOM = 20

    /** Unit colour: Theme.kt's mutedForeground, light and dark. */
    private const val UNIT_LIGHT = 0xFF636A6E.toInt()
    private const val UNIT_DARK = 0xFF81878A.toInt()

    /**
     * Three spaces (≈ 10 dp) between parts; [MARK_GAP], a space plus a thin space (≈ 3.5 dp; a space alone gave ≈ 2 dp,
     * a thin one ≈ 1 dp), between a mark and its number.
     */
    private const val BETWEEN = "   "
    private const val MARK_GAP = " \u2009"

    /** After a stop's last part: two spaces, then "avg · 1:40" in the unit colour. */
    private const val STOP_GAP = "  "
    private const val STOP_WORD = "avg · "

    private var dark = false

    fun setGeoJson(style: Style, json: String) {
        (style.getSource(SOURCE) as? GeoJsonSource)?.setGeoJson(json)
    }

    fun setCellsJson(style: Style, json: String) {
        (style.getSource(SOURCE_CELLS) as? GeoJsonSource)?.setGeoJson(json)
    }

    /** Adds the sources, images and layers for [parts], above everything but the phone's dot; [fade] as in [setFade]. */
    fun add(style: Style, json: String, cellsJson: String, dark: Boolean, density: Float, parts: Parts, until: Long, opacity: Float, fade: Boolean) {
        this.dark = dark
        setFade(style, fade)
        style.addSource(GeoJsonSource(SOURCE, json, GeoJsonOptions().withMaxZoom(SOURCE_MAX_ZOOM)))
        style.addSource(GeoJsonSource(SOURCE_CELLS, cellsJson))
        addPlate(style, PLATE, dark, density)
        style.addImage(DOWN_MARK, mark(up = false, if (dark) DOWN_DARK else DOWN_LIGHT, density))
        style.addImage(UP_MARK, mark(up = true, UP, density))
        ModemTrack.CELL_COLORS.forEachIndexed { index, color -> style.addImage("$CELL_DOT$index", cellDot(color, density)) }
        val muted = if (dark) UNIT_DARK else UNIT_LIGHT
        style.addImage(DOWN_MARK + AHEAD, mark(up = false, ModemTrack.ahead(if (dark) DOWN_DARK else DOWN_LIGHT, muted), density))
        style.addImage(UP_MARK + AHEAD, mark(up = true, ModemTrack.ahead(UP, muted), density))
        ModemTrack.CELL_COLORS.forEachIndexed { index, color -> style.addImage("$CELL_DOT_AHEAD$index", cellDot(ModemTrack.ahead(color, muted), density)) }
        val across = arrayOf(Property.TEXT_ANCHOR_BOTTOM, Property.TEXT_ANCHOR_TOP)
        val along = arrayOf(Property.TEXT_ANCHOR_LEFT, Property.TEXT_ANCHOR_RIGHT)
        for (ahead in listOf(AHEAD, "")) for ((id, anchors) in listOf(LAYER_ACROSS to across, LAYER_ALONG to along, LAYER_CELLS to across + along)) {
            val source = if (id == LAYER_CELLS) SOURCE_CELLS else SOURCE
            // Where two labels would overlap: the longer cell stretch, or the label of the coarser zoom.
            val order = if (id == LAYER_CELLS) Expression.product(Expression.literal(-1), Expression.get("k")) else Expression.get("k")
            style.addLayer(
                SymbolLayer(id + ahead, source).withProperties(
                    PropertyFactory.textFont(arrayOf(MapGlyphs.NAME)),
                    PropertyFactory.textSize(12f),
                    PropertyFactory.textVariableAnchor(anchors),
                    PropertyFactory.textRadialOffset(1f),
                    PropertyFactory.textPadding(3f),
                    // Keep each line whole: MapLibre wraps past 10 em by default, and "(↓) 1250  (↑) 120" is longer.
                    PropertyFactory.textMaxWidth(60f),
                    PropertyFactory.iconImage(PLATE),
                    PropertyFactory.iconTextFit(Property.ICON_TEXT_FIT_BOTH),
                    // ≈ 6 dp each side, ≈ 3.5 dp above and below the digits.
                    PropertyFactory.iconTextFitPadding(arrayOf(1.5f, 6.5f, 1.5f, 6.5f)),
                    PropertyFactory.symbolSortKey(order),
                ),
            )
        }
        apply(style, parts, until)
        setOpacity(style, opacity)
    }

    /** Shows the enabled [parts], each where it has data; with none enabled, no labels. */
    fun apply(style: Style, parts: Parts, until: Long) {
        for (ahead in listOf("", AHEAD)) {
            val wanted = wanted(parts, ahead)
            for (id in LAYERS) {
                val layer = style.getLayer(id + ahead) as? SymbolLayer ?: continue
                layer.setProperties(PropertyFactory.visibility(if (wanted.isEmpty()) Property.NONE else Property.VISIBLE))
                if (wanted.isNotEmpty()) layer.setProperties(PropertyFactory.textField(text(wanted, parts.unit != null)))
            }
            val dot = Expression.concat(Expression.literal(if (ahead.isEmpty()) CELL_DOT else CELL_DOT_AHEAD), Expression.toString(Expression.get("c")))
            style.getLayer(LAYER_CELLS + ahead)?.setProperties(
                PropertyFactory.visibility(if (parts.cells) Property.VISIBLE else Property.NONE),
                PropertyFactory.textField(
                    Expression.format(Expression.formatEntry(Expression.image(dot)), Expression.formatEntry(" "), Expression.formatEntry(Expression.get("n"), inked(ahead))),
                ),
            )
        }
        setUntil(style, parts, until)
    }

    /**
     * Whether labels fade in and out as they are placed or give way (MapLibre's placement transitions, for the whole
     * map). Off while recording: a stop's label at the phone changes with each reading, MapLibre treats changed text as
     * a new label, and a fade would keep it invisible about a third of the time.
     */
    fun setFade(style: Style, on: Boolean) {
        val transition = style.transition
        if (transition.isEnablePlacementTransitions == on) return
        style.transition = org.maplibre.android.style.layers.TransitionOptions(transition.duration, transition.delay, on)
    }

    /**
     * Splits labels into those passed by [until] and those ahead, each in its own layers (only enabled ones: a filter
     * change lays out the source's labels again). A label shows from its zoom on (whole zoom levels: the filter sees the
     * tile's).
     */
    fun setUntil(style: Style, parts: Parts, until: Long) {
        val wanted = wanted(parts, "")
        val across = Expression.gte(Expression.get("h"), 0)
        val zoomed = Expression.gte(Expression.zoom(), Expression.get("z"))
        for (ahead in listOf("", AHEAD)) {
            val moment = MapEngine.moment(until)
            val side = if (ahead.isEmpty()) Expression.lte(Expression.get("t"), moment) else Expression.gt(Expression.get("t"), moment)
            if (wanted.isNotEmpty()) for (id in LAYERS) {
                val written = Expression.any(*wanted.map { it.first }.toTypedArray())
                (style.getLayer(id + ahead) as? SymbolLayer)?.setFilter(Expression.all(zoomed, side, written, if (id == LAYER_ACROSS) across else Expression.not(across)))
            }
            if (parts.cells) (style.getLayer(LAYER_CELLS + ahead) as? SymbolLayer)?.setFilter(side)
        }
    }

    /** Fades the labels with the track on a SIM switch (MapEngine.setModemTrackOpacity). */
    fun setOpacity(style: Style, value: Float) {
        for (ahead in listOf("", AHEAD)) {
            val shown = if (ahead.isEmpty()) value else value * AHEAD_OPACITY
            for (id in LAYERS + LAYER_CELLS) style.getLayer(id + ahead)?.setProperties(PropertyFactory.textOpacity(shown), PropertyFactory.iconOpacity(shown))
        }
    }

    /** Enabled parts in order: the condition that a label has each, and its text (marks muted when [ahead]). */
    private fun wanted(parts: Parts, ahead: String): List<Pair<Expression, Array<Expression.FormatEntry>>> {
        val wanted = ArrayList<Pair<Expression, Array<Expression.FormatEntry>>>()
        parts.unit?.let { unit -> wanted += Expression.has("v") to level(unit, ahead) }
        if (parts.down) wanted += Expression.has("d") to way(DOWN_MARK, "d", ahead)
        if (parts.up) wanted += Expression.has("u") to way(UP_MARK, "u", ahead)
        return wanted
    }

    /**
     * Text of the [wanted] parts a label has, in order: the value ([numbered]: the first part) on its own line, the
     * speeds below separated by [BETWEEN] (one line does not fit), and a stop's "avg · 1:40" last. One case per subset
     * (largest first), since a label may have the value without speeds, or one direction without the other.
     */
    private fun text(wanted: List<Pair<Expression, Array<Expression.FormatEntry>>>, numbered: Boolean): Expression {
        val number = if (numbered) wanted[0] else null
        val stopped = Expression.has("s")
        val stop = arrayOf(
            Expression.formatEntry(STOP_GAP),
            Expression.formatEntry(Expression.concat(Expression.literal(STOP_WORD), Expression.get("s")), Expression.FormatOption.formatTextColor(unitColor())),
        )
        val cases = ArrayList<Expression>()
        for (mask in (1 until (1 shl wanted.size)).sortedByDescending { Integer.bitCount(it) }) {
            val chosen = wanted.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            val entries = chosen.flatMapIndexed { index, part ->
                val before = when {
                    index == 0 -> emptyList()
                    chosen[index - 1] === number -> listOf(Expression.formatEntry("\n"))
                    else -> listOf(Expression.formatEntry(BETWEEN))
                }
                before + part.second
            }
            val has = wanted.mapIndexed { index, part -> if (mask and (1 shl index) != 0) part.first else Expression.not(part.first) }
            cases += Expression.all(*(has + stopped).toTypedArray())
            cases += Expression.format(*(entries + stop).toTypedArray())
            cases += Expression.all(*has.toTypedArray())
            cases += Expression.format(*entries.toTypedArray())
        }
        cases += Expression.format(Expression.formatEntry(""))
        return Expression.switchCase(*cases.toTypedArray())
    }

    private fun unitColor(): Int = if (dark) UNIT_DARK else UNIT_LIGHT

    /** The value (TrackLabels.valueText), then [unit] in the muted colour. */
    private fun level(unit: String, ahead: String): Array<Expression.FormatEntry> = arrayOf(
        Expression.formatEntry(Expression.get("v"), inked(ahead)),
        Expression.formatEntry(" $unit", Expression.FormatOption.formatTextColor(unitColor())),
    )

    /** Direction mark, [MARK_GAP], then the rate written under [key] (TrackLabels.rateText). */
    private fun way(mark: String, key: String, ahead: String): Array<Expression.FormatEntry> = arrayOf(
        Expression.formatEntry(Expression.image(Expression.literal(mark + ahead))),
        Expression.formatEntry(MARK_GAP),
        Expression.formatEntry(Expression.get(key), inked(ahead)),
    )

    /**
     * A label's colour, given to each of its parts: next to a part with its own, the layer's stays that of the base map
     * before.
     */
    internal fun ink(dark: Boolean): Int = if (dark) 0xFFEEF3F8.toInt() else 0xFF0D1117.toInt()

    private fun inked(ahead: String): Expression.FormatOption = Expression.FormatOption.formatTextColor(if (ahead.isEmpty()) ink(dark) else unitColor())

    /** Adds a label's background as image [id]: a plain round-cornered plate, [dark] or light; its centre stretches. */
    internal fun addPlate(style: Style, id: String, dark: Boolean, density: Float) {
        val corner = 7f * density
        val side = ceil(2 * corner + 2 * density).toInt()
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        bitmap.density = (density * 160).roundToInt()
        val canvas = Canvas(bitmap)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (dark) 0xCC12171A.toInt() else 0xE6FFFFFF.toInt() }
        canvas.drawRoundRect(RectF(0f, 0f, side.toFloat(), side.toFloat()), corner, corner, fill)
        val middle = listOf(ImageStretches(corner, side - corner))
        style.addImage(id, bitmap, middle, middle, ImageContent(0f, 0f, side.toFloat(), side.toFloat()))
    }

    /** Bitmap for an inline image [sideDp] across; a clear strip below lifts it level with the digits (+ [nudgeDp]). */
    private fun textPicture(sideDp: Float, density: Float, nudgeDp: Float = 0f): Pair<Bitmap, Float> {
        val lift = (DIGITS_MIDDLE_DP + IMAGE_DROP_DP - sideDp / 2 + nudgeDp).coerceAtLeast(0f)
        val side = sideDp * density
        val bitmap = Bitmap.createBitmap(ceil(side).toInt(), ceil(side + lift * density).toInt(), Bitmap.Config.ARGB_8888)
        bitmap.density = (density * 160).roundToInt()
        return bitmap to side
    }

    /**
     * The speed test's DirectionMark (SpeedTestScreen.kt) in [color], [MARK_DP] across: a ring with an arrow pointing
     * [up] or down, strokes 1/12 of the size (at least 1 dp), round caps.
     */
    private fun mark(up: Boolean, color: Int, density: Float): Bitmap {
        val (bitmap, side) = textPicture(MARK_DP, density, MARK_NUDGE_DP)
        val canvas = Canvas(bitmap)
        val line = maxOf(side / 12f, density)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            strokeWidth = line
            strokeCap = Paint.Cap.ROUND
            this.color = color
        }
        val x = side / 2
        canvas.drawCircle(x, side / 2, side / 2 - line / 2, paint)
        val top = side * 0.27f
        val bottom = side * 0.73f
        val tip = if (up) top else bottom
        val head = side * 0.17f
        val back = if (up) head else -head
        canvas.drawLine(x, top, x, bottom, paint)
        canvas.drawLine(x, tip, x - head, tip + back, paint)
        canvas.drawLine(x, tip, x + head, tip + back, paint)
        return bitmap
    }

    /** A cell's dot: its colour in a dark rim, as in TrackCellsPanel. */
    private fun cellDot(color: Int, density: Float): Bitmap {
        val (bitmap, side) = textPicture(CELL_DOT_DP, density)
        val canvas = Canvas(bitmap)
        val rim = density
        canvas.drawCircle(side / 2, side / 2, side / 2, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = 0x990B0F12.toInt() })
        canvas.drawCircle(side / 2, side / 2, side / 2 - rim, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
        return bitmap
    }
}
