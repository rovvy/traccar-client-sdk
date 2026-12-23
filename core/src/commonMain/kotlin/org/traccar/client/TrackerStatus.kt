package org.traccar.client

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What the tracker is doing, for an app to show without reading the log. Times are epoch milliseconds.
 * One per process: a new config (a new tracker) keeps writing to the same status.
 */
data class TrackerStatus(
    /** Tracking is on. */
    val enabled: Boolean = false,
    /**
     * When tracking was last switched on, or when this process began with it on; uploads before it belong to the run
     * before.
     */
    val startedAt: Long? = null,
    /** Stop detection paused the location updates (the phone stands still). */
    val paused: Boolean = false,
    /** The newest position the tracker kept (a fix that passed the filter, or a heartbeat). */
    val lastPositionTime: Long? = null,
    val lastLatitude: Double? = null,
    val lastLongitude: Double? = null,
    /** The time of the newest location fix (the fix's own time): any fix the location source gave, kept or dropped by
     *  the filter, or a heartbeat that carried one. A heartbeat without a fix, or with the phone's older cached
     *  location, does not move it. Moves in steps of at least 30 s; cleared when tracking starts. */
    val lastFixTime: Long? = null,
    /** The newest upload attempt and its HTTP status; 0 when there was no answer (no network, timeout). */
    val lastUploadTime: Long? = null,
    val lastUploadCode: Int? = null,
    /** Positions wait to be sent and the phone has no network (the sync loop waits for it). */
    val waitingForNetwork: Boolean = false,
    /** The first of the uploads that got no answer (no network, timeout) since the last answer of any code; null
     *  once a server answered. */
    val noAnswerSince: Long? = null,
    /** The newest upload the server took (2xx). */
    val lastSentTime: Long? = null,
    /** Positions kept on the phone that the server has not taken yet; null until the queue was counted. */
    val pending: Int? = null,
    /** The battery profile in use ([BatteryProfile.name]); null: none (the config's own interval). */
    val profile: String? = null,
    /** An alarm the app raised ([Tracker.raiseAlarm]) is not sent yet. */
    val alarmWaiting: Boolean = false,
    /** When an alarm was sent whose place is still looked for; null: none. */
    val alarmSentAt: Long? = null,
    /** The newest start was a test: how many positions with a place the server took in it ([TestRun]); null: no test. */
    val testTaken: Int? = null,
    /** The phone's own Location switch is off, so no position can come. Android, looked at while the tracking service runs. */
    val locationOff: Boolean = false,
)

private val status = MutableStateFlow(TrackerStatus())

/** The tracker's status, updated as it changes. */
val trackerStatus: StateFlow<TrackerStatus> = status.asStateFlow()

internal fun updateStatus(transform: (TrackerStatus) -> TrackerStatus) = status.update(transform)

/** Tests: back to the start. */
internal fun resetStatus() {
    status.value = TrackerStatus()
}
