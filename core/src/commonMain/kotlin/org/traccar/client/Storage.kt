package org.traccar.client

import kotlin.concurrent.Volatile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Every write to the SDK's database goes through here. The phone's storage can be full: the write is then given up, not
 * thrown, as an exception nobody catches ends the app, and tracking and the SOS with it. What was not saved is the
 * caller's to keep in memory. Reads still work then, and are not caught.
 */
internal object Storage {

    @Volatile
    private var failure: String? = null

    /**
     * Runs [write], also when the caller is cancelled meanwhile, so the answer is always the truth. False: not saved.
     * The first failure in a row is logged, and the first save after it, as the log may have lost the line by then.
     */
    suspend fun save(write: () -> Unit): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        val before = failure
        try {
            write()
            failure = null
            if (before != null) Log.log("Phone storage: saving works again, it failed with: $before")
            true
        } catch (e: Exception) {
            failure = e.message ?: e.toString()
            if (before == null) Log.log("Phone storage: saving fails, going on without it: $failure")
            false
        }
    }
}

/** What the SDK keeps on the phone is JSON. A key this version does not know (a newer SDK saved it) is skipped. */
internal val keptJson = Json { ignoreUnknownKeys = true }

/** [text] as it was kept, null when there is none or it cannot be read (logged): a boot or an update never crashes on it. */
internal inline fun <reified T> readKept(text: String?): T? = try {
    text?.let { keptJson.decodeFromString<T>(it) }
} catch (e: IllegalArgumentException) {
    Log.log("Saved ${T::class.simpleName} unreadable: ${e.message}")
    null
}
