package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.flow.MutableStateFlow
import org.traccar.client.db.Database

/** The database, the HTTP client and the network listener are opened once per process, not once per tracker. */
class ProcessPartsTest {

    private val opened = mutableListOf<Boolean>() // each time the parts were opened: in memory or not
    private var storageFull = false

    private val keeper = ProcessPartsKeeper { inMemory ->
        if (storageFull && !inMemory) error("disk I/O error")
        opened += inMemory
        val database = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { Database.Schema.create(it) }
        ProcessParts(database.opened(), HttpClient(MockEngine { respondOk() }), object : NetworkMonitor {
            override val isOnline = MutableStateFlow(true)
        })
    }

    /** Three looks for the parts, then a tracker with a config: opened once, the same for all. */
    @Test
    fun openedOnce() {
        val first = assertNotNull(keeper.open())
        repeat(2) { assertSame(first, keeper.open()) }
        assertSame(first, keeper.openOrInMemory())
        assertEquals(listOf(false), opened)
    }

    /** A database that cannot be opened (full storage): none, nothing thrown, and the next look opens it. */
    @Test
    fun triedAgainWhenItCannotOpen() {
        storageFull = true
        assertNull(keeper.open())
        storageFull = false
        assertNotNull(keeper.open())
        assertEquals(listOf(false), opened)
    }

    /** The app gives its config while the database cannot be opened: one in memory, kept until the process ends. */
    @Test
    fun inMemoryWhenItCannotOpen() {
        storageFull = true
        val parts = keeper.openOrInMemory()
        storageFull = false
        assertSame(parts, keeper.open())
        assertEquals(listOf(true), opened)
    }
}
