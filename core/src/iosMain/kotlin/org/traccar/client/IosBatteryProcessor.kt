package org.traccar.client

import kotlin.math.roundToInt
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceBatteryState

class IosBatteryProcessor : PositionProcessor {

    override suspend fun process(position: Position): Position = position.copy(
        battery = position.battery ?: readBattery(),
        charging = position.charging ?: readCharging(),
    )
}

/** The battery level in percent; null: not known. */
internal fun readBattery(): Int? {
    val level = monitoredDevice().batteryLevel
    return if (level >= 0f) (level * 100).roundToInt() else null
}

/** On a charger; null: not known. */
internal fun readCharging(): Boolean? = when (monitoredDevice().batteryState) {
    UIDeviceBatteryState.UIDeviceBatteryStateCharging,
    UIDeviceBatteryState.UIDeviceBatteryStateFull -> true
    UIDeviceBatteryState.UIDeviceBatteryStateUnplugged -> false
    else -> null
}

/** iOS tells the battery's state only once monitoring is on. */
private fun monitoredDevice(): UIDevice = UIDevice.currentDevice.apply { batteryMonitoringEnabled = true }
