package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.traccar.client.db.Database

class ConfigStore(driver: SqlDriver) {

    private val queries = Database(driver).configQueries

    /** False: not saved ([Storage]); the tracker runs with [config] all the same, until the process ends. */
    suspend fun save(config: Config): Boolean = Storage.save { queries.saveConfig(keptJson.encodeToString(config)) }

    /** Null also when it cannot be read; the app's next init saves a new one. */
    suspend fun load(): Config? = withContext(Dispatchers.IO) { readKept(queries.selectConfig().executeAsOneOrNull()) }

    suspend fun clear(): Boolean = Storage.save { queries.clearConfig() }
}
