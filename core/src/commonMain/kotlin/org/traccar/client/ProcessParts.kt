package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import org.traccar.client.db.Database

/**
 * What the process opens once and every tracker shares, whatever its config: the database with its queue and its
 * state, the HTTP client and the network monitor. A new config builds a new tracker, and none of these end with the
 * old one: Android refuses an app more than about 100 network listeners, after which no tracker could be built.
 */
internal class ProcessParts(val database: SqlDriver, val httpClient: HttpClient, val network: NetworkMonitor) {
    val queue: PositionQueue = DatabaseQueue(database)

    private var states: StateStore? = null

    /** Read from the database once: with full storage a new tracker would find there whether an earlier one was on. */
    suspend fun states(): StateStore = states ?: StateStore.create(database).also { states = it }
}

/** [inMemory]: with an empty database that ends with the process. Throws when the database cannot be read. */
internal expect fun createProcessParts(inMemory: Boolean): ProcessParts

/** This database once it was read, closed and thrown out when it cannot be: it only opens with the first query. */
internal fun SqlDriver.opened(): SqlDriver = try {
    also { Database(it).configQueries.selectConfig().executeAsOneOrNull() }
} catch (e: Exception) {
    close()
    throw e
}

/** Opens the [ProcessParts] with [create] at the first call that can, and keeps them. One call at a time. */
internal class ProcessPartsKeeper(private val create: (inMemory: Boolean) -> ProcessParts) {

    private var kept: ProcessParts? = null

    /** Null when the database cannot be opened now (the phone's storage is full): the next call tries again. */
    fun open(): ProcessParts? = kept ?: try {
        create(false).also { kept = it }
    } catch (e: Exception) {
        Log.log("Database not opened: ${e.message}")
        null
    }

    /** With a database in memory when the phone's cannot be opened: tracking and SOS work until the process ends. */
    fun openOrInMemory(): ProcessParts = open() ?: create(true).also { kept = it }
}
