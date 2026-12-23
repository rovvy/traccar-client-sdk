package org.traccar.client

import kotlin.time.Clock
import kotlinx.serialization.Serializable

@Serializable
data class State(
    val enabled: Boolean = false,
    val paused: Boolean = false,
    val lastAcceptedLocation: Position? = null,
    /** The newest alarm raised, sent or not. */
    val alarm: RaisedAlarm? = null,
    /** The newest start was a test: how it goes, or how it went. Null: tracking for good. */
    val test: TestRun? = null,
) {
    /**
     * Whether tracking runs at [now]. A test whose time ran out while the app was closed ends with its next fix or
     * heartbeat: until then it no longer counts, or an app would leave out the start that is due.
     */
    fun isTracking(now: Long = Clock.System.now().toEpochMilliseconds()): Boolean = enabled && test?.isOver(now) != true

    /** Tracking until it is stopped, so no test. */
    val forGood: Boolean get() = enabled && test == null

    /** An alarm is still to be sent. */
    val alarmWaiting: Boolean get() = alarm?.waiting == true

    /** An alarm is still to be sent, or its place is still looked for. */
    val alarmOpen: Boolean get() = alarm?.done == false

    /** The phone must let the SDK work with the app closed. */
    val busy: Boolean get() = enabled || alarmOpen

    /** The alarm raised at [time], null when another took its place or none was raised. */
    internal fun raised(time: Long): RaisedAlarm? = alarm?.takeIf { it.time == time }
}
