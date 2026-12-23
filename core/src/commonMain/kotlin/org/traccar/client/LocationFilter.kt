package org.traccar.client

import kotlin.math.abs

class LocationFilter(
    config: Config,
    private val stateStore: StateStore,
    private val log: (String) -> Unit = Log::log,
) : PositionProcessor {

    private val locationConfig: LocationConfig = config.location
    private var lastAccepted: Position? = stateStore.state.value.lastAcceptedLocation
    private var dropped = 0 // fixes since the last kept one: an iPhone gives one a second, too many for a log line each
    private var lastProcessedPaused: Boolean = stateStore.state.value.paused

    override suspend fun process(position: Position): Position? {
        if (position.heartbeat || position.latitude == null || position.longitude == null) {
            anchorRest(position)
            log("Heartbeat accepted")
            return position
        }
        val previous = lastAccepted
        val currentPaused = stateStore.state.value.paused
        if (currentPaused != lastProcessedPaused) {
            lastProcessedPaused = currentPaused
            return accept("Transition", position)
        }
        if (previous == null) return accept("Location", position)
        val timeTrigger = locationConfig.intervalSeconds > 0 &&
            (position.time - previous.time) >= locationConfig.intervalSeconds * 1000L - intervalTolerance(locationConfig)
        val distanceTrigger = locationConfig.distanceMeters > 0 &&
            distanceMeters(previous, position) >= locationConfig.distanceMeters
        val angleTrigger = locationConfig.angleDegrees > 0 &&
            previous.bearing != null && position.bearing != null &&
            bearingChange(previous.bearing, position.bearing) >= locationConfig.angleDegrees
        if (timeTrigger || distanceTrigger || angleTrigger) return accept("Location", position)
        dropped++
        return null
    }

    private suspend fun accept(kind: String, position: Position): Position {
        val fix = describeFix(lastAccepted, position)
        persistAccepted(position)
        log("$kind accepted $fix" + if (dropped > 0) ", $dropped dropped before it" else "")
        dropped = 0
        return position
    }

    /**
     * The rest began without a fix of its own: the first heartbeat with a newer one marks the rest spot. The last place
     * before the stop may be far away, and the phone would soon seem to have left its rest ([leftRest]).
     */
    private suspend fun anchorRest(heartbeat: Position) {
        if (lastProcessedPaused || !stateStore.state.value.paused) return
        if (heartbeat.latitude == null || heartbeat.longitude == null || heartbeat.accuracy == null) return
        if (heartbeat.time <= (lastAccepted?.time ?: 0)) return
        lastProcessedPaused = true
        persistAccepted(heartbeat)
    }

    private suspend fun persistAccepted(position: Position) {
        lastAccepted = position
        stateStore.update { it.copy(lastAcceptedLocation = position) }
    }

    private fun bearingChange(from: Double, to: Double): Double {
        val diff = abs(from - to)
        return if (diff > 180) 360 - diff else diff
    }

    private companion object {
        /**
         * The platform is asked for a fix every interval, and the filter keeps a fix once an interval has passed.
         * A fix that comes a little early (timing jitter) would miss the filter and the next kept one would come a
         * whole interval later, doubling the gap. A tenth of the interval, at most five seconds, is accepted early.
         */
        fun intervalTolerance(config: LocationConfig): Long = (config.intervalSeconds * 100L).coerceAtMost(5000L)
    }
}
