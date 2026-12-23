package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.traccar.client.db.Database

class LogStore(driver: SqlDriver) {

    private val queries = Database(driver).logEntryQueries

    /** False: not saved ([Storage]). */
    suspend fun insert(message: String, time: Long = Clock.System.now().toEpochMilliseconds()): Boolean =
        Storage.save { queries.insert(time = time, message = message) }

    suspend fun all(): List<LogEntry> = withContext(Dispatchers.IO) {
        queries.selectAll().executeAsList().map {
            LogEntry(time = it.time, message = it.message)
        }
    }

    suspend fun clear(): Boolean = Storage.save { queries.clear() }

    suspend fun trim(keep: Int): Boolean = Storage.save { queries.trim(keep.toLong()) }
}
