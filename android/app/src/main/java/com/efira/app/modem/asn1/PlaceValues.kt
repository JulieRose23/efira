package com.efira.app.modem.asn1

import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

/**
 * What the numbers of a place or a speed in LPP's types (TS 37.355 6.4.1) mean, by the coding of TS 23.032 clauses 6 and
 * 8. The fields' names are common words ("altitude", "bearing", "confidence"), so a node is recognised by the ones it
 * must have, and only its own fields are read.
 */
internal class PlaceValues private constructor(private val kind: Kind, private val south: Boolean) {
    private enum class Kind { PLACE, SPEED }

    /** The field's value in words: "48.13739° N", "3.3 m"; null for other fields. */
    fun meaning(field: AsnNode): String? {
        val number = field.value?.toLongOrNull() ?: return null
        return if (kind == Kind.PLACE) place(field.name, number) else speed(field.name, number)
    }

    private fun place(name: String, n: Long): String? = when (name) {
        // 23 and 24 bits (6.1): steps of about a metre, so five decimals. The sign of a latitude is a field of its own.
        "degreesLatitude" -> degrees(n * 90.0 / (1 shl 23), 5, if (south) "S" else "N")
        "degreesLongitude" -> degrees(n * 360.0 / (1 shl 24), 5, if (n < 0) "W" else "E")
        // High accuracy, 32 bits signed (6.1a): steps of millimetres.
        "degreesLatitude-r15", "degreesLatitude-r16" -> degrees(n * 90.0 / (1L shl 31), 8, if (n < 0) "S" else "N")
        "degreesLongitude-r15", "degreesLongitude-r16" -> degrees(n * 180.0 / (1L shl 31), 8, if (n < 0) "W" else "E")
        "altitude" -> "$n m"
        "altitude-r15", "altitude-r16" -> "${round(n / 128.0, 2)} m"
        // 6.2, 6.4; high accuracy 6.2a. Release 16's scalable ranges are left as sent.
        "uncertainty", "uncertaintySemiMajor", "uncertaintySemiMinor", "uncertaintyRadius" -> metres(10.0, 0.1, n)
        "uncertaintyAltitude" -> metres(45.0, 0.025, n)
        "uncertaintySemiMajor-r15", "uncertaintySemiMinor-r15", "uncertaintyAltitude-r15" -> metres(0.3, 0.02, n)
        // From north to the major axis (7.3.3).
        "orientationMajorAxis", "orientationMajorAxis-r15", "orientationMajorAxis-r16" -> "$n°"
        "confidence", "confidence-r15", "confidence-r16", "horizontalConfidence-r15", "horizontalConfidence-r16", "verticalConfidence-r15", "verticalConfidence-r16" ->
            if (n == 0L) "no information" else "$n %"
        // An arc (6.6, 6.7): steps of 5 m and 2°.
        "innerRadius" -> "${n * 5} m"
        "offsetAngle", "includedAngle" -> "${n * 2}°"
        else -> null
    }

    private fun speed(name: String, n: Long): String? = when (name) {
        // Clockwise from north (8.8).
        "bearing" -> "$n°"
        "horizontalSpeed", "verticalSpeed" -> "$n km/h"
        "uncertaintySpeed", "horizontalUncertaintySpeed", "verticalUncertaintySpeed" -> if (n == 255L) "not specified" else "$n km/h"
        else -> null
    }

    companion object {
        /** The reader for [node]'s fields, or null if it is neither a place nor a speed. */
        fun of(node: AsnNode): PlaceValues? {
            val fields = node.children
            if (fields.size < 2) return null
            return when {
                fields[0].name == "bearing" && fields[1].name == "horizontalSpeed" -> PlaceValues(Kind.SPEED, false)
                fields[0].name.startsWith("degreesLatitude-r1") -> PlaceValues(Kind.PLACE, false)
                fields[0].name == "latitudeSign" && fields[1].name == "degreesLatitude" -> PlaceValues(Kind.PLACE, fields[0].value == "south")
                else -> null
            }
        }

        /**
         * The first place in [node]: "48.13739° N, 11.57549° E"; empty if all its bits are zero, as an anonymous copy has
         * them; null if there is none.
         */
        fun first(node: AsnNode): String? {
            val values = of(node)?.takeIf { it.kind == Kind.PLACE } ?: return node.children.firstNotNullOfOrNull(::first)
            val latitude = node.children.first { it.name.startsWith("degreesLatitude") }
            val longitude = node.children.firstOrNull { it.name.startsWith("degreesLongitude") } ?: return null
            // Zero bits are the range's lowest value, −180°, for the longitude.
            if (latitude.value == "0" && (longitude.value == "0" || longitude.value == "-8388608")) return ""
            return "${values.meaning(latitude)}, ${values.meaning(longitude)}"
        }

        /** The same from degrees, south and west negative. */
        fun written(latitude: Double, longitude: Double): String = degrees(latitude, 5, if (latitude < 0) "S" else "N") + ", " + degrees(longitude, 5, if (longitude < 0) "W" else "E")

        /**
         * A fix's own values, named alike everywhere: its GNSS time of day, milliseconds within the hour ("228251 (03:48.251
         * past the hour)"), and what it was found by ("'10001'B (a-gnss, sensor)"). Null for other fields.
         */
        fun fix(name: String, value: String): String? = when {
            name.startsWith("gnss-TOD-msec") -> value.toIntOrNull()?.takeIf { it in 0..3_599_999 }
                ?.let { ms -> "%d (%02d:%02d.%03d past the hour)".format(Locale.ROOT, ms, ms / 60_000, ms / 1000 % 60, ms % 1000) }
            name.startsWith("locationSource-r") && value.startsWith("'") -> value.drop(1).mapIndexedNotNull { at, bit -> if (bit == '1') SOURCES.getOrNull(at) else null }
                .takeIf { it.isNotEmpty() }?.let { "$value (${it.joinToString(", ")})" }
            else -> null
        }

        /** LocationSource-r13's bits, by the names 37.355 gives them. */
        private val SOURCES = listOf("a-gnss", "wlan", "bt", "tbs", "sensor", "ha-gnss", "motion-sensor", "dl-tdoa", "dl-aod", "dl-aiml")

        private fun degrees(value: Double, decimals: Int, side: String) = "${round(abs(value), decimals)}° $side"

        /** The uncertainty r = [c]((1 + [x])^k − 1). */
        private fun metres(c: Double, x: Double, k: Long): String {
            val r = c * ((1 + x).pow(k.toDouble()) - 1)
            return "${round(r, if (r < 1) 2 else if (r < 100) 1 else 0)} m"
        }

        private fun round(value: Double, decimals: Int) = "%.${decimals}f".format(Locale.ROOT, value)
    }
}
