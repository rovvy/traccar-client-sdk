package org.traccar.client

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One good fix per interval for a platform whose location updates must never stop (iPhone, battery profiles): the
 * updates run at a low accuracy, which costs little, and at the full one only while a fix is taken. The rough updates
 * in between are never passed on.
 */
internal class SpacedFixes(
    /** Every update of the location source, rough ones too. */
    private val updates: Flow<Position>,
    /** Switches the source between its full accuracy (true) and the low one (false). */
    private val fullAccuracy: (Boolean) -> Unit,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    /**
     * Gives [emit] a fix every [interval], the first one an [interval] after [last] (epoch milliseconds; null: now),
     * until cancelled. With no good fix it tries again after [RETRY].
     */
    suspend fun run(interval: Duration, last: Long?, emit: (Position) -> Unit) {
        fullAccuracy(false)
        var from = last
        var wait = interval
        while (true) {
            awaitDue(from, wait)
            val fix = take()
            fix?.let(emit)
            from = now()
            wait = if (fix != null) interval else minOf(RETRY, interval)
        }
    }

    /**
     * One fix at full accuracy: the first within [GOOD_METERS], or after [WINDOW] the best one so far, if that is
     * within [USABLE_METERS]. Null: none. Leaves the source at the low accuracy.
     */
    suspend fun take(): Position? {
        val since = now()
        var best: Position? = null
        fullAccuracy(true)
        try {
            withTimeoutOrNull(WINDOW) {
                updates.first { fix ->
                    val accuracy = fix.accuracy
                    // older: a rough one from before, or the phone's cached one; below 0: not valid (iOS)
                    if (accuracy == null || accuracy < 0 || fix.time < since) return@first false
                    if (accuracy <= (best?.accuracy ?: USABLE_METERS)) best = fix
                    accuracy <= GOOD_METERS
                }
            }
        } finally {
            fullAccuracy(false)
        }
        if (best == null) Log.log("No good fix within $WINDOW")
        return best
    }

    /** Looks at the clock at each rough update as well: a timer can be late on a sleeping phone. */
    private suspend fun awaitDue(from: Long?, wait: Duration) {
        while (true) {
            val left = remaining(from, wait)
            if (left <= Duration.ZERO) return
            withTimeoutOrNull(left) { updates.first { remaining(from, wait) <= Duration.ZERO } }
        }
    }

    private fun remaining(from: Long?, wait: Duration): Duration {
        val passed = now() - (from ?: return Duration.ZERO)
        return if (passed < 0) Duration.ZERO else wait - passed.milliseconds // a clock set back counts as due
    }

    companion object {
        val WINDOW = 30.seconds
        val RETRY = 1.minutes
        const val GOOD_METERS = 20.0
        const val USABLE_METERS = 50.0
    }
}
