package org.traccar.client

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

internal object Log {

    @Volatile
    var store: LogStore? = null

    @Volatile
    var retention: Int = 5000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Lines not saved yet, with their time: those logged before the store is open (the service's first lines after a
     * restart by Android or a reboot come before the tracker is built) and those the phone's storage had no room for.
     * Saved with the next line that can be; at most the newest [WAITING_MAX].
     */
    private val waiting = ArrayDeque<LogEntry>()
    private val lock = Mutex()
    private const val WAITING_MAX = 100

    fun log(message: String) {
        val entry = LogEntry(time = Clock.System.now().toEpochMilliseconds(), message = message)
        scope.launch {
            lock.withLock {
                waiting.addLast(entry)
                val open = store
                while (open != null && waiting.isNotEmpty() && open.insert(waiting.first().message, waiting.first().time)) {
                    waiting.removeFirst()
                }
                if (waiting.size > WAITING_MAX) waiting.removeFirst()
                if (waiting.isEmpty()) open?.trim(retention)
            }
        }
    }

    /** The lines saved, then those not saved yet. */
    suspend fun all(): List<LogEntry> = lock.withLock { store?.all().orEmpty() + waiting }

    suspend fun clear() {
        lock.withLock {
            waiting.clear()
            store?.clear()
        }
    }
}
