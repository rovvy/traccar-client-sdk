package org.traccar.client

import kotlinx.serialization.Serializable

/**
 * Tracking that starts and stops by itself at set times (an event's tracking times): [startAt] and [stopAt] in
 * milliseconds since the epoch, null for none. The app sets it ([setTrackingSchedule] on Android); the SDK keeps it on
 * the phone, so it holds after the app is closed, an app update or a reboot.
 *
 * A start happens once: after it, only the stop is kept, so a rider who then stops tracking by hand is not started
 * again (after a reboot either). [remindAt] is for that rider: a notice when tracking is still off then. A stop ends the
 * schedule.
 */
@Serializable
data class TrackingSchedule(val startAt: Long? = null, val stopAt: Long? = null, val remindAt: Long? = null) {

    enum class Step { START, STOP, REMIND, NONE }

    /**
     * What is due at [now] with tracking [enabled] or not: the stop once its time has come (nothing when already off);
     * else the start, then the reminder, once its time has come (nothing when already on). A start or reminder whose
     * stop time has passed is never due, so a phone that was off for the whole window does not start afterwards.
     */
    fun stepAt(now: Long, enabled: Boolean): Step = when {
        stopAt.hasCome(now) -> if (enabled) Step.STOP else Step.NONE
        enabled -> Step.NONE
        startAt.hasCome(now) -> Step.START
        remindAt.hasCome(now) -> Step.REMIND
        else -> Step.NONE
    }

    /** What is left once the step due at [now] was handled: a time that has come is dropped. */
    fun after(now: Long): TrackingSchedule =
        if (stopAt.hasCome(now)) TrackingSchedule()
        else copy(startAt = startAt.takeUnless { it.hasCome(now) }, remindAt = remindAt.takeUnless { it.hasCome(now) })

    /** The next time the phone has to wake for this schedule after [now], null when none. */
    fun nextAt(now: Long): Long? = listOfNotNull(startAt, stopAt, remindAt).filter { it > now }.minOrNull()

    val isEmpty: Boolean get() = startAt == null && stopAt == null && remindAt == null

    private fun Long?.hasCome(now: Long): Boolean = this != null && now >= this
}
