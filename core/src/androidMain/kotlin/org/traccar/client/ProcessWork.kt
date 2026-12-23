package org.traccar.client

import android.content.BroadcastReceiver
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** A scope for work outside the trackers, such as building one. What fails is logged, with where: it must not end the app. */
internal fun workScope() = CoroutineScope(
    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
        Log.log("Background work failed: " + e.stackTraceToString().lineSequence().take(5).joinToString(" ") { it.trim() })
    },
)

/** For work that lasts as long as the process. */
internal val processScope = workScope()

/** Does [work] for a broadcast; Android lets the app run until it is done, for a few seconds at most. */
internal fun BroadcastReceiver.launchWork(work: suspend () -> Unit) {
    val pending = goAsync()
    processScope.launch {
        try {
            work()
        } finally {
            pending.finish()
        }
    }
}
