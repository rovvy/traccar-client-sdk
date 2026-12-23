package org.traccar.client

import kotlin.test.Test
import kotlin.test.assertEquals

/** A fix in a log line: the coordinates, then the distance from the last kept fix and the accuracy when known. */
class DescribeFixTest {

    private fun fix(latitude: Double? = 45.8, accuracy: Double? = 8.4) =
        Position(latitude = latitude, longitude = 24.15, accuracy = accuracy, time = 0)

    /** Both known: whole metres, after the coordinates (0.0009 degrees of latitude is about 100 m). */
    @Test
    fun distanceAndAccuracy() =
        assertEquals("45.8009,24.15 (100 m from the last, ±8 m)", describeFix(fix(), fix(latitude = 45.8009)))

    /** The first fix has no distance, and neither has one after a kept position without coordinates. */
    @Test
    fun noDistanceWithoutALastFix() {
        assertEquals("45.8,24.15 (±8 m)", describeFix(null, fix()))
        assertEquals("45.8,24.15 (±8 m)", describeFix(fix(latitude = null), fix()))
    }

    /** An accuracy the phone could not tell (none, negative, not a number) is left out and never breaks the filter. */
    @Test
    fun unknownAccuracyIsLeftOut() {
        for (accuracy in listOf(null, -1.0, Double.NaN))
            assertEquals("45.8,24.15 (0 m from the last)", describeFix(fix(), fix(accuracy = accuracy)))
        assertEquals("45.8,24.15", describeFix(null, fix(accuracy = null)))
    }
}
