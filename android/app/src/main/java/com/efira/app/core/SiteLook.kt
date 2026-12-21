package com.efira.app.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Colours of the sites' marks, told apart on the dark, the light and the satellite map; [key] is the table's name for one. */
enum class SiteColor(val key: String, val rgb: Int) {
    RED("red", 0xD32D1F),
    ORANGE("orange", 0xF07D1A),
    GOLD("gold", 0xD9B000),
    LIME("lime", 0x8CB82B),
    GREEN("green", 0x1E9E55),
    TEAL("teal", 0x0FB5AE),
    SKY("sky", 0x5CC4F5),
    BLUE("blue", 0x1E7FB9),
    INDIGO("indigo", 0x4B50CF),
    VIOLET("violet", 0x9A4FD3),
    MAGENTA("magenta", 0xE6157E),
    PINK("pink", 0xF59AC0),
    BROWN("brown", 0x8F5B34),
    GREY("grey", 0x7A8794),
}

/**
 * Shapes of the sites' marks. No circle: the track's dots and the phone's place are circles. [corners] are x, y pairs
 * around the place, y downwards, in units of the diamond's half; the shapes' areas are close, so none looks larger.
 */
enum class SiteShape(val key: String, val corners: FloatArray) {
    DIAMOND("diamond", floatArrayOf(0f, -1f, 1f, 0f, 0f, 1f, -1f, 0f)),
    SQUARE("square", floatArrayOf(-0.75f, -0.75f, 0.75f, -0.75f, 0.75f, 0.75f, -0.75f, 0.75f)),
    TRIANGLE("triangle", floatArrayOf(0f, -1.14f, 1.08f, 0.68f, -1.08f, 0.68f)),

    /** A triangle pointing down. */
    WEDGE("wedge", floatArrayOf(0f, 1.14f, -1.08f, -0.68f, 1.08f, -0.68f)),
    HEXAGON("hexagon", around(6) { 0.93f }),
    STAR("star", around(10) { if (it % 2 == 0) 1.16f else 0.56f });

    companion object {
        fun ofKey(key: String): SiteShape? = entries.firstOrNull { it.key == key }
    }
}

/** [count] corners around the place from the top clockwise, each at its [radius]. */
private fun around(count: Int, radius: (Int) -> Float): FloatArray = FloatArray(count * 2) { at ->
    val angle = 2 * PI * (at / 2) / count
    radius(at / 2) * (if (at % 2 == 0) sin(angle) else -cos(angle)).toFloat()
}

/** How a site is drawn: its colour, 0xRRGGBB, and the shape of its mark. */
data class SiteLook(val rgb: Int, val shape: SiteShape) {
    val hex: String get() = "#%06X".format(java.util.Locale.ROOT, rgb)

    companion object {
        /** For sites of no known network. */
        val UNKNOWN = SiteLook(SiteColor.GREY.rgb, SiteShape.DIAMOND)
    }
}
