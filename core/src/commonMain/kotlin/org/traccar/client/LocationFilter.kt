package org.traccar.client

import kotlin.math.abs

class LocationFilter(
    config: Config,
    private val stateStore: StateStore,
) : PositionProcessor {

    private val locationConfig: LocationConfig = config.location
    private var lastAccepted: Position? = stateStore.state.value.lastAcceptedLocation
    private var lastProcessedPaused: Boolean = stateStore.state.value.paused

    override suspend fun process(position: Position): Position? {
        if (position.heartbeat || position.latitude == null || position.longitude == null) {
            Log.log("Heartbeat accepted")
            return position
        }
        val currentPaused = stateStore.state.value.paused
        if (currentPaused != lastProcessedPaused) {
            lastProcessedPaused = currentPaused
            persistAccepted(position)
            Log.log("Transition accepted ${position.latitude},${position.longitude}")
            return position
        }
        val previous = lastAccepted
        if (previous == null) {
            persistAccepted(position)
            Log.log("Location accepted ${position.latitude},${position.longitude}")
            return position
        }
        val timeTrigger = locationConfig.intervalSeconds > 0 &&
            (position.time - previous.time) >= locationConfig.intervalSeconds * 1000L - intervalTolerance(locationConfig)
        val distanceTrigger = locationConfig.distanceMeters > 0 &&
            distanceMeters(previous, position) >= locationConfig.distanceMeters
        val angleTrigger = locationConfig.angleDegrees > 0 &&
            previous.bearing != null && position.bearing != null &&
            bearingChange(previous.bearing, position.bearing) >= locationConfig.angleDegrees
        if (timeTrigger || distanceTrigger || angleTrigger) {
            persistAccepted(position)
            Log.log("Location accepted ${position.latitude},${position.longitude}")
            return position
        }
        Log.log("Location filtered ${position.latitude},${position.longitude}")
        return null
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
