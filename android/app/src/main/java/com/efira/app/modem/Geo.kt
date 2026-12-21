package com.efira.app.modem

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * [accuracyM]: the radius the phone gives for its own place (68 %); null where that is not known, as in a log. The
 * overload is for the viewers' Java readers.
 */
class LatLon @JvmOverloads constructor(val lat: Double, val lon: Double, val accuracyM: Float? = null)

object Geo {
    /** B8 is heard from 15 km and more, nothing from beyond this: a cell is not named by a site further away. */
    const val MAX_DISTANCE_M = 60_000.0

    fun distance(from: LatLon, to: LatLon): Double = distance(from.lat, from.lon, to.lat, to.lon)

    /** Metres along the great circle. */
    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * 6_371_008.8 * asin(sqrt(a))
    }
}
