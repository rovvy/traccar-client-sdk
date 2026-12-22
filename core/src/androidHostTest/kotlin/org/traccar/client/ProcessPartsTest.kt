package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.traccar.client.db.Database

/** The database, the HTTP client and the network listener are opened once per process, not once per tracker. */
class ProcessPartsTest {

    @AfterTest
    fun restore() {
        newProcessParts = ::createProcessParts
    }

    /** Three looks for a tracker, each of which sets one up from the start (none is kept): the parts are opened once. */
    @Test
    fun openedOnce() = runTest {
        var opened = 0
        newProcessParts = {
            opened++
            val database = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { Database.Schema.create(it) }
            ProcessParts(database, HttpClient(MockEngine { respondOk() }), object : NetworkMonitor {
                override val isOnline = MutableStateFlow(true)
            })
        }
        repeat(3) { assertNull(sharedTracker()) }
        assertEquals(1, opened)
    }
}
