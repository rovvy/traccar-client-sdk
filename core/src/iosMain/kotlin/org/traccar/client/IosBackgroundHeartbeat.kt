package org.traccar.client

import kotlin.time.Duration.Companion.seconds
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.BackgroundTasks.BGAppRefreshTask
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSDate
import platform.Foundation.dateByAddingTimeInterval

/**
 * The heartbeat at rest: a timer, which runs while the location updates at rest keep the app awake (IosLocationSource),
 * and a background refresh, which iOS runs when it likes, for an app it suspended or ended all the same.
 */
class IosBackgroundHeartbeat(
    scope: ComponentCoroutineScope,
    config: Config,
    state: StateFlow<State>,
) : SignalSource {

    private val intervalSeconds = config.location.heartbeatIntervalSeconds
    override val signals = MutableSharedFlow<Signal>(replay = 1, extraBufferCapacity = 8)

    init {
        instance = this
        scope.observeState(state, { it.enabled && it.paused }, inactive = false) { active ->
            if (!active) {
                cancelScheduled()
                return@observeState
            }
            while (true) {
                scheduleNext(intervalSeconds) // moved on at each tick: it fires only once the timer has stopped
                delay(intervalSeconds.seconds)
                signals.emit(Signal.HeartbeatTick)
            }
        }
    }

    companion object {
        private const val TASK_IDENTIFIER = "org.traccar.client.heartbeat"
        private val TASK_WORK_TIMEOUT = 25.seconds

        private var registered = false
        private var instance: IosBackgroundHeartbeat? = null

        fun register() {
            if (registered) return
            BGTaskScheduler.sharedScheduler.registerForTaskWithIdentifier(
                identifier = TASK_IDENTIFIER,
                usingQueue = null,
            ) { task -> handleTask(task as BGAppRefreshTask) }
            registered = true
        }

        @OptIn(ExperimentalForeignApi::class)
        private fun scheduleNext(intervalSeconds: Int) {
            if (intervalSeconds <= 0) return
            val request = BGAppRefreshTaskRequest(identifier = TASK_IDENTIFIER)
            request.earliestBeginDate = NSDate().dateByAddingTimeInterval(intervalSeconds.toDouble())
            BGTaskScheduler.sharedScheduler.submitTaskRequest(request, null)
            Log.log("Heartbeat scheduled in ${intervalSeconds}s")
        }

        private fun cancelScheduled() {
            BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(TASK_IDENTIFIER)
            Log.log("Heartbeat task cancelled")
        }

        private fun handleTask(task: BGAppRefreshTask) {
            Log.log("Heartbeat task fired")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            task.setExpirationHandler {
                scope.cancel()
                task.setTaskCompletedWithSuccess(false)
            }
            scope.launch {
                val tracker = sharedTracker() ?: run {
                    task.setTaskCompletedWithSuccess(false)
                    return@launch
                }
                scheduleNext(tracker.config.location.heartbeatIntervalSeconds)
                val before = trackerStatus.value.lastUploadTime
                instance?.signals?.tryEmit(Signal.HeartbeatTick)
                // iOS may suspend the app once the task is complete: the fix and its upload come first
                withTimeoutOrNull(TASK_WORK_TIMEOUT) { trackerStatus.first { it.lastUploadTime != before } }
                task.setTaskCompletedWithSuccess(true)
            }
        }
    }
}
