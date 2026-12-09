package org.traccar.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * [trackerStatus] for Swift, which cannot collect a Kotlin flow directly: [onChange] gets the status now and at every
 * change, on the main thread, until [StatusWatch.close]. The Flutter plugin sends each one to the app's status stream.
 */
fun watchTrackerStatus(onChange: (TrackerStatus) -> Unit): StatusWatch =
    StatusWatch(CoroutineScope(Dispatchers.Main).launch { trackerStatus.collect { onChange(it) } })

class StatusWatch internal constructor(private val job: Job) {
    fun close() = job.cancel()
}
