package org.traccar.client

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import androidx.core.content.getSystemService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/** Keeps the phone awake for an alarm, until it and its place are sent, and while tracking moves when the config asks for it. */
class WakeLockHolder(
    scope: ComponentCoroutineScope,
    context: Context,
    config: Config,
    state: StateFlow<State>,
) : SignalSource {

    override val signals: Flow<Signal> = emptyFlow()

    private val powerManager: PowerManager? = context.applicationContext.getSystemService()
    private var wakeLock: PowerManager.WakeLock? = null

    init {
        val whileMoving = config.wakeLock
        scope.observeState(state, { it.alarmOpen || whileMoving && it.locationMode() == LocationMode.Active }, inactive = false) { awake ->
            if (awake) acquire() else release()
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquire() {
        if (wakeLock != null) return
        wakeLock = powerManager
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "traccar:tracker")
            ?.also {
                it.acquire()
                Log.log("Wakelock acquired")
            }
    }

    private fun release() {
        wakeLock?.release() ?: return
        wakeLock = null
        Log.log("Wakelock released")
    }
}
