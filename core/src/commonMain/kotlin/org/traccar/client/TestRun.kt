package org.traccar.client

import kotlinx.serialization.Serializable

/** Tracking to try it out, which stops by itself ([Tracker.startTest]). */
@Serializable
data class TestRun(
    /** It stops once the server took this many positions with a place, */
    val positions: Int,
    /** and at the first fix or heartbeat after this time (epoch milliseconds). */
    val until: Long,
    /** How many of them the server took so far. */
    val taken: Int = 0,
    /** The newest place among them. */
    val newestPlace: Long = 0,
) {
    internal val left: Int get() = positions - taken

    internal fun isOver(now: Long): Boolean = left <= 0 || now >= until

    /**
     * The server took [sent]: each new place counts. A heartbeat without a fix repeats the last known place, with its
     * old time, which does not show that the phone finds itself.
     */
    internal fun plus(sent: List<Position>): TestRun {
        val places = sent.filter { it.latitude != null && it.time > newestPlace }.map { it.time }.toSet()
        return copy(taken = taken + places.size, newestPlace = places.maxOrNull() ?: newestPlace)
    }
}
