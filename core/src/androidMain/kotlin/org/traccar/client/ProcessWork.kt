package org.traccar.client

import android.content.BroadcastReceiver
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** For work that is not part of a tracker, such as building it. What fails is logged: it must not end the app. */
internal val processScope = CoroutineScope(
    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.log("Background work failed: $e") },
)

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
