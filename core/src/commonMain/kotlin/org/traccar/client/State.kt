package org.traccar.client

import kotlinx.serialization.Serializable

@Serializable
data class State(
    val enabled: Boolean = false,
    val paused: Boolean = false,
    val lastAcceptedLocation: Position? = null,
    /** The newest alarm raised, sent or not. */
    val alarm: RaisedAlarm? = null,
) {
    val alarmWaiting: Boolean get() = alarm?.waiting == true

    /** The phone must let the SDK work with the app closed: tracking is on, or an alarm waits to be sent. */
    val busy: Boolean get() = enabled || alarmWaiting
}
