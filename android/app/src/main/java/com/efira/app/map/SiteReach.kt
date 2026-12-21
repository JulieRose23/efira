package com.efira.app.map

import com.efira.app.core.FileSite
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.TransitionOptions
import org.maplibre.android.style.sources.GeoJsonSource
import kotlin.math.cos
import kotlin.math.sin

/** The circle that a site stands in, where its place is approximate ([FileSite.accuracyM]). */
internal class SiteReach {
    /** A circle of [radiusM] in the colour [hex]. */
    class Circle(val lat: Double, val lon: Double, val radiusM: Double, val hex: String)

    private var circle: Circle? = null

    /** Adds the layers under [above], with the circle if there is one. */
    fun add(style: Style, above: String) {
        style.addSource(GeoJsonSource(SOURCE, outline(circle)))
        style.addLayerBelow(FillLayer(FILL, SOURCE).withProperties(PropertyFactory.fillOpacity(0f), PropertyFactory.fillAntialias(false)), above)
        style.addLayerBelow(LineLayer(LINE, SOURCE).withProperties(PropertyFactory.lineOpacity(0f), PropertyFactory.lineWidth(1.2f)), above)
        paint(style)
    }

    /** Shows [next], or takes the last away; both fade. */
    fun show(style: Style?, next: Circle?) {
        if (next == null && circle == null) return
        circle = next
        style ?: return
        // One that goes keeps its outline while it fades.
        if (next != null) (style.getSource(SOURCE) as? GeoJsonSource)?.setGeoJson(outline(next))
        paint(style)
    }

    private fun paint(style: Style) {
        val shown = circle
        val fade = TransitionOptions(FADE_MS, 0)
        (style.getLayer(FILL) as? FillLayer)?.apply {
            fillOpacityTransition = fade
            setProperties(PropertyFactory.fillOpacity(if (shown != null) 0.08f else 0f))
            if (shown != null) setProperties(PropertyFactory.fillColor(shown.hex))
        }
        (style.getLayer(LINE) as? LineLayer)?.apply {
            lineOpacityTransition = fade
            setProperties(PropertyFactory.lineOpacity(if (shown != null) 0.7f else 0f))
            if (shown != null) setProperties(PropertyFactory.lineColor(shown.hex))
        }
    }

    private fun outline(circle: Circle?): String {
        if (circle == null) return """{"type":"FeatureCollection","features":[]}"""
        val tall = circle.radiusM / METRES_PER_DEGREE
        val wide = tall / cos(Math.toRadians(circle.lat))
        val corners = (0..CORNERS).joinToString(",") { at ->
            val turn = 2 * Math.PI * (at % CORNERS) / CORNERS
            "[${circle.lon + wide * sin(turn)},${circle.lat + tall * cos(turn)}]"
        }
        return """{"type":"Feature","geometry":{"type":"Polygon","coordinates":[[$corners]]},"properties":{}}"""
    }

    private companion object {
        const val SOURCE = "file-site-reach"
        const val FILL = "file-site-reach-fill"
        const val LINE = "file-site-reach-line"
        const val FADE_MS = 220L
        const val CORNERS = 72
        const val METRES_PER_DEGREE = 111_195.0
    }
}
