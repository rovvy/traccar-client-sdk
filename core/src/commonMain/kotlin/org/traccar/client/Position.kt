package org.traccar.client

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class Position(
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracy: Double? = null,
    val time: Long,
    val altitude: Double? = null,
    val speed: Double? = null,
    val bearing: Double? = null,
    val battery: Int? = null,
    val charging: Boolean? = null,
    val alarm: String? = null,
    /** An alarm's place was taken at another time than [time], which is when the alarm was raised ([RaisedAlarm]). */
    val fixTime: Long? = null,
    @Transient val heartbeat: Boolean = false,
)
