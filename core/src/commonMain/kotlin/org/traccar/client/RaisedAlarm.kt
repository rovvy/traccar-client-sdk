package org.traccar.client

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.Serializable

/**
 * An alarm (an SOS) the app raised ([Tracker.raiseAlarm]), kept on the phone with the state. One at a time: a new one
 * takes the place of the one before.
 */
@Serializable
data class RaisedAlarm(
    /** As the server gets it, such as `sos-injury`. */
    val name: String,
    /** When it was raised (epoch milliseconds). Every copy of it carries this time: a server tells alarms apart by it. */
    val time: Long,
    /** Whose it is ([Config.deviceId] when it was raised): it is sent as theirs, whoever uses the phone by then. */
    val deviceId: String,
    /** The best place known for it, with its own time; null: none. */
    val place: Position? = null,
    /** When the phone last tried to send it (epoch milliseconds). */
    val triedAt: Long? = null,
    /** When the server took it (epoch milliseconds). */
    val sentAt: Long? = null,
    /** [place] was found after the alarm went, and the server does not have it yet. */
    val placeWaits: Boolean = false,
    /** Nothing is left to do for it: sent, with its place if one was found, or given up. */
    val done: Boolean = false,
) {
    /** Still to be sent. */
    val waiting: Boolean get() = sentAt == null && !done

    /** Given up without being sent ([AlarmSender.GIVE_UP]). */
    val dropped: Boolean get() = sentAt == null && done

    /** What is sent for it: its [place] if it has one, always with the time the alarm was raised. */
    internal fun position(): Position =
        (place ?: Position(time = time)).copy(time = time, fixTime = place?.time, alarm = name)

    internal fun placeAge(now: Long): Duration = place?.let { (now - it.time).milliseconds } ?: Duration.INFINITE

    /**
     * The place of [places] most likely to say where the alarm is at [now], null when none can: one taken over
     * [PLACE_LIMIT] before the alarm was raised would show the person in the wrong place. The more exact one counts, an
     * older one as if [DRIFT] meters less exact for each second since: the last good fix beats a rough new one.
     */
    internal fun bestPlace(places: List<Position?>, now: Long): Position? = places.filterNotNull()
        .filter { it.latitude != null && it.longitude != null && (it.accuracy ?: 0.0) >= 0 }
        .filter { it.time >= time - PLACE_LIMIT.inWholeMilliseconds }
        .minByOrNull { (it.accuracy ?: UNKNOWN_ACCURACY) + (now - it.time).coerceAtLeast(0) / 1000 * DRIFT }

    internal companion object {
        val PLACE_LIMIT = 15.minutes
        private const val DRIFT = 2.0
        private const val UNKNOWN_ACCURACY = 100.0
    }
}
