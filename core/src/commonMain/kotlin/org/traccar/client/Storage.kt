package org.traccar.client

import kotlin.concurrent.Volatile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

/**
 * Every write to the SDK's database goes through here. The phone's storage can be full: the write is then given up, not
 * thrown, as an exception nobody catches ends the app, and tracking and the SOS with it. What was not saved is the
 * caller's to keep in memory. Reads still work then, and are not caught.
 */
internal object Storage {

    @Volatile
    private var failing = false

    /** Runs [write]. False: not saved; the first failure in a row is logged, with its reason. */
    suspend fun save(write: () -> Unit): Boolean = withContext(Dispatchers.IO) {
        try {
            write()
            failing = false
            true
        } catch (e: Exception) {
            if (!failing) {
                failing = true
                Log.log("Phone storage: saving fails, going on without it: ${e.message}")
            }
            false
        }
    }
}
