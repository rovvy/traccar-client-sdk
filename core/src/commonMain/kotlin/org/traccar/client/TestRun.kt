package org.traccar.client

import kotlinx.serialization.Serializable

/** Tracking to try it out, which stops by itself ([Tracker.startTest]). */
@Serializable
data class TestRun(
    /** It stops once the server took this many positions with a place, */
    val positions: Int,
    /** and at this time (epoch milliseconds) at the latest. */
    val until: Long,
    /** How many of them the server took so far. */
    val taken: Int = 0,
) {
    internal val left: Int get() = positions - taken

    internal fun isOver(now: Long): Boolean = left <= 0 || now >= until
}
