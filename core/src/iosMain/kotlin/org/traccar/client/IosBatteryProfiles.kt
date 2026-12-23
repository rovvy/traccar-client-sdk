package org.traccar.client

import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.plus
import platform.Foundation.NSProcessInfo
import platform.Foundation.isLowPowerModeEnabled

/**
 * The battery profile in use while tracking runs ([active]; null: none), looked up every minute. The parts of the
 * tracker follow it as they run: a rebuilt tracker, as on Android, would start its location updates anew, which iOS
 * refuses in the background when location is allowed only while using the app.
 */
class IosBatteryProfiles(
    scope: ComponentCoroutineScope,
    config: Config,
    state: StateFlow<State>,
) {
    private val profiles = config.batteryProfiles
    private val current = MutableStateFlow<BatteryProfile?>(null)
    val active: StateFlow<BatteryProfile?> = current.asStateFlow()

    init {
        // the main thread: the battery is read from UIKit
        if (profiles.isNotEmpty()) {
            (scope + Dispatchers.Main).observeState(state, { it.enabled }, inactive = false) { enabled ->
                if (!enabled) {
                    use(null)
                    return@observeState
                }
                val choice = BatteryProfileChoice(profiles)
                while (true) {
                    use(choice.choose(read()))
                    delay(1.minutes)
                }
            }
        }
    }

    private fun use(profile: BatteryProfile?) {
        current.value = profile
        updateStatus { it.copy(profile = profile?.name) }
    }

    private fun read() = BatteryReading(
        level = readBattery(),
        charging = readCharging() == true,
        batterySaver = NSProcessInfo.processInfo.isLowPowerModeEnabled(),
    )
}
