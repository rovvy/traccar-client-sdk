package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient

/**
 * What the process opens once and every tracker shares, whatever its config: the database, the HTTP client and the
 * network monitor. A new config builds a new tracker, and none of these end with the old one: Android refuses an app
 * more than about 100 network listeners, after which no tracker could be built.
 */
internal class ProcessParts(val database: SqlDriver, val httpClient: HttpClient, val network: NetworkMonitor)

internal expect fun createProcessParts(): ProcessParts
