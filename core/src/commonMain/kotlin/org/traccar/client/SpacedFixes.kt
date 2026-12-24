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
     * until cancelled. With no good fix it tries again after [RETRY], and once nothing went out for [heartbeat] it
     * gives a heartbeat without a place, so the phone does not look lost.
     */
    suspend fun run(interval: Duration, heartbeat: Duration, last: Long?, emit: (Position) -> Unit) {
        fullAccuracy(false)
        var from = last
        var lastOut = last ?: now()
        var wait = interval
        while (true) {
            awaitDue(updates, from, wait, now)
            val fix = take()
            from = now()
            if (fix != null) {
                emit(fix)
                lastOut = from
            } else if (from - lastOut !in 0 until heartbeat.inWholeMilliseconds) {
                emit(Position(time = from, heartbeat = true))
                lastOut = from
            }
            wait = if (fix != null) interval else minOf(RETRY, interval)
        }
    }

    /**
     * One fix at full accuracy ([bestFix]), within [USABLE_METERS]. Null: none. Leaves the source at the low accuracy.
     */
    suspend fun take(): Position? {
        fullAccuracy(true)
        val fix = try {
            bestFix(updates, USABLE_METERS, now)
        } finally {
            fullAccuracy(false)
        }
        if (fix == null) Log.log("No good fix within $WINDOW")
        return fix
    }

    companion object {
        val WINDOW = 30.seconds
        val RETRY = 1.minutes
        const val GOOD_METERS = 20.0
        const val USABLE_METERS = 50.0

        /**
         * The first new fix of [updates] within [GOOD_METERS], or after [WINDOW] the best one so far, if that is within
         * [usableMeters]. Null: none.
         */
        suspend fun bestFix(
            updates: Flow<Position>,
            usableMeters: Double,
            now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        ): Position? {
            val since = now()
            var best: Position? = null
            withTimeoutOrNull(WINDOW) {
                updates.first { fix ->
                    // older: a rough one from before, or the phone's cached one
                    if (fix.time < since || !fix.isWithin(best?.accuracy ?: usableMeters)) return@first false
                    best = fix
                    fix.isWithin(GOOD_METERS)
                }
            }
            return best
        }
    }
}

/**
 * Until [wait] has passed since [from] (epoch milliseconds; null: due at once). Looks at the clock at each of [signs] as
 * well: a timer can be late on a sleeping phone. [signs] must not end.
 */
internal suspend fun awaitDue(
    signs: Flow<*>,
    from: Long?,
    wait: Duration,
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    fun remaining(): Duration {
        val passed = now() - (from ?: return Duration.ZERO)
        return if (passed < 0) Duration.ZERO else wait - passed.milliseconds // a clock set back counts as due
    }
    while (true) {
        val left = remaining()
        if (left <= Duration.ZERO) return
        withTimeoutOrNull(left) { signs.first { remaining() <= Duration.ZERO } }
    }
}

/** Whether the place is valid (iOS: an accuracy below 0 is not) and accurate to [meters]. */
internal fun Position.isWithin(meters: Double): Boolean = accuracy.let { it != null && it >= 0 && it <= meters }
