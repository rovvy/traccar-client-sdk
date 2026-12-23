package org.traccar.client

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

private const val EARTH_RADIUS_METERS = 6_371_000.0

/** Metres between two positions that both have coordinates. */
internal fun distanceMeters(from: Position, to: Position): Double {
    val fromLatitudeRadians = from.latitude!! * PI / 180
    val toLatitudeRadians = to.latitude!! * PI / 180
    val latitudeDelta = (to.latitude - from.latitude) * PI / 180
    val longitudeDelta = (to.longitude!! - from.longitude!!) * PI / 180
    val haversine = sin(latitudeDelta / 2).pow(2) +
        cos(fromLatitudeRadians) * cos(toLatitudeRadians) * sin(longitudeDelta / 2).pow(2)
    return 2 * EARTH_RADIUS_METERS * asin(sqrt(haversine))
}

/**
 * [fix] in a log line: its coordinates, then in whole metres how far it is from [last] (the last kept one) and its
 * accuracy, each only when known. A reader who gets the log without coordinates still has the two figures.
 */
internal fun describeFix(last: Position?, fix: Position): String {
    val distance = last?.takeIf { it.latitude != null && it.longitude != null }?.let { distanceMeters(it, fix) }
    val details = listOfNotNull(
        wholeMeters(distance)?.let { "$it m from the last" },
        wholeMeters(fix.accuracy)?.let { "±$it m" },
    )
    return "${fix.latitude},${fix.longitude}" + if (details.isEmpty()) "" else details.joinToString(", ", " (", ")")
}

/** Null for a value the phone could not tell: iOS gives a negative accuracy then, and rounding NaN throws. */
private fun wholeMeters(value: Double?): Long? = value?.takeIf { it >= 0 && it.isFinite() }?.roundToLong()

/**
 * Whether [fix] is surely more than [radius] metres from where the phone came to rest ([rest]), whatever the error of
 * both. False when either says no coordinates or accuracy, or when [fix] is not newer (a cached location).
 */
internal fun leftRest(rest: Position?, fix: Position?, radius: Int): Boolean {
    if (rest?.latitude == null || rest.longitude == null || fix?.latitude == null || fix.longitude == null) return false
    val error = (rest.accuracy ?: return false) + (fix.accuracy ?: return false)
    return fix.time > rest.time && distanceMeters(rest, fix) > radius + error
}
