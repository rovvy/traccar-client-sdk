package org.traccar.client

import kotlin.time.TimeSource
import kotlinx.serialization.Serializable

/**
 * A battery profile: fewer location fixes while the battery is low. The app gives the profiles in [Config.batteryProfiles];
 * the SDK picks one by itself from the battery level, charging and battery saver ([chooseBatteryProfile]) and runs with
 * that profile's interval and heartbeat. No profile active means the config as given. Android rebuilds the tracker for it
 * ([Config.applied]); the iPhone changes the running one ([BatteryProfileChoice]), since iOS may refuse a new start of the
 * location updates in the background.
 */
@Serializable
data class BatteryProfile(
    /** Shown in the status ([TrackerStatus.profile]) and the log, e.g. "eco". */
    val name: String,
    /** Comes on at this battery level or lower, when the phone is not charging. */
    val enterPercent: Int,
    /** Goes off once the level is this or higher (above [enterPercent], so a level going 30, 31, 30 does not switch back
     *  and forth). */
    val leavePercent: Int,
    val intervalSeconds: Int,
    val heartbeatIntervalSeconds: Int,
    /** Comes on as well while the phone's battery saver is on (and not charging), whatever the level. */
    val withBatterySaver: Boolean = false,
)

/** The shortest time between two switches (charging goes back to no profile at once). */
internal const val BATTERY_PROFILE_HOLD_MS = 10 * 60_000L

/** What the choice reads from the phone. [level] null: not known (no change). */
data class BatteryReading(val level: Int?, val charging: Boolean, val batterySaver: Boolean)

/**
 * The profile to use now: [current] the active one (null: none), [sinceMs] when it last changed, [holdMs] the shortest
 * time between two changes. Rules:
 * - charging: none, at once (no hold);
 * - else the lowest-level profile that applies: its level reached ([BatteryProfile.enterPercent]), its battery saver, or
 *   the active one whose [BatteryProfile.leavePercent] is not reached yet; a profile with a lower [enterPercent] wins;
 * - a change waits until [holdMs] passed since the last one, so a level reading up and down does not rebuild the tracker
 *   every minute.
 * Returns the profile's name, or null for none.
 */
fun chooseBatteryProfile(
    profiles: List<BatteryProfile>,
    current: String?,
    reading: BatteryReading,
    sinceMs: Long,
    nowMs: Long,
    holdMs: Long,
): String? {
    if (profiles.isEmpty()) return null
    if (reading.charging) return null
    val level = reading.level ?: return current?.takeIf { name -> profiles.any { it.name == name } }
    val target = profiles.sortedBy { it.enterPercent }.firstOrNull { p ->
        level <= p.enterPercent || (p.withBatterySaver && reading.batterySaver) || (p.name == current && level < p.leavePercent)
    }?.name
    if (target == current) return current
    // the active profile was removed from the config: no wait
    if (current != null && profiles.none { it.name == current }) return target
    return if (nowMs - sinceMs >= holdMs) target else current
}

/** [chooseBatteryProfile] over one run of the tracker: keeps the profile in use and when it came on. */
internal class BatteryProfileChoice(private val profiles: List<BatteryProfile>, private val now: () -> Long = sinceNow()) {

    private var current: String? = null
    private var sinceMs = -BATTERY_PROFILE_HOLD_MS // the clock starts at 0: the first choice applies at once

    fun choose(reading: BatteryReading): BatteryProfile? {
        val nowMs = now()
        val target = chooseBatteryProfile(profiles, current, reading, sinceMs, nowMs, BATTERY_PROFILE_HOLD_MS)
        if (target != current) {
            Log.log("Battery profile ${current ?: "none"} -> ${target ?: "none"}")
            current = target
            sinceMs = nowMs
        }
        return profiles.firstOrNull { it.name == target }
    }

    private companion object {
        /** Milliseconds from here on, whatever happens to the phone's clock. */
        fun sinceNow(): () -> Long = TimeSource.Monotonic.markNow().let { start -> { start.elapsedNow().inWholeMilliseconds } }
    }
}

/**
 * [location] as the iPhone runs it in this profile: never more fixes than without one, since the filter keeps them no
 * more often, and with no heartbeat of its own the config's.
 */
internal fun BatteryProfile.over(location: LocationConfig): LocationConfig = location.copy(
    intervalSeconds = maxOf(intervalSeconds, location.intervalSeconds),
    heartbeatIntervalSeconds = heartbeatIntervalSeconds.takeIf { it > 0 } ?: location.heartbeatIntervalSeconds,
)

/**
 * The config the tracker runs with: the active profile's interval and heartbeat in place of the config's own. No distance
 * then: it would count instead of the interval ([effective]), and the profile would save nothing.
 */
fun Config.applied(): Config {
    val p = batteryProfiles.firstOrNull { it.name == activeProfile } ?: return this
    return copy(
        location = location.copy(
            distanceMeters = 0,
            intervalSeconds = p.intervalSeconds,
            heartbeatIntervalSeconds = p.heartbeatIntervalSeconds,
        ),
    )
}
