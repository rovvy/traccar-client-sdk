package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.traccar.client.db.Database
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The state the phone keeps: what a restart finds is the newest one, an alarm above all. */
class StateStoreTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)

    @AfterTest
    fun close() = driver.close()

    /** Changes from several threads at the same moment: they all count, and the last save is the newest state. */
    @Test
    fun changesAtOnce() = runBlocking(Dispatchers.Default) {
        repeat(50) {
            var saved: State? = null
            val store = StateStore(State()) { saved = it }
            coroutineScope {
                repeat(100) {
                    launch { store.update { it.copy(alarm = RaisedAlarm("sos", (it.alarm?.time ?: 0) + 1, "x")) } }
                }
            }
            assertEquals(100, store.state.value.alarm?.time)
            assertEquals(store.state.value, saved)
        }
    }

    /** Read back after a restart: the alarm with its place and times. A key of a newer SDK is passed over. */
    @Test
    fun readBack() = runTest {
        Database.Schema.create(driver)
        val place = Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 900)
        val state = State(enabled = true, alarm = RaisedAlarm("sos-injury", 1000, "rider-1", place, placeWaits = true))
        StateStore.create(driver).update { state }
        assertEquals(state, StateStore.create(driver).state.value)
        Database(driver).stateQueries.saveState("""{"enabled":true,"someNewKey":3}""")
        assertEquals(State(enabled = true), StateStore.create(driver).state.value)
    }
}
