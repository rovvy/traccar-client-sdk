package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.traccar.client.db.Database
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The state the phone keeps: what a restart finds is the newest one, an alarm above all. */
@OptIn(ExperimentalCoroutinesApi::class)
class StateStoreTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)

    @AfterTest
    fun close() = driver.close()

    /** Two changes at the same moment, the first one slow to save: the last save has both. */
    @Test
    fun twoChangesAtOnce() = runTest {
        val slow = CompletableDeferred<Unit>()
        val saves = mutableListOf<State>()
        val store = StateStore(State()) { state ->
            if (saves.isEmpty()) slow.await()
            saves += state
        }
        val alarm = RaisedAlarm("sos-injury", 1000)
        launch { store.update { it.copy(enabled = true) } }
        launch { store.update { it.copy(alarm = alarm) } }
        runCurrent()
        assertEquals(State(enabled = true, alarm = alarm), store.state.value, "both count at once")
        slow.complete(Unit)
        runCurrent()
        assertEquals(State(enabled = true, alarm = alarm), saves.last())
    }

    /** Read back after a restart: the alarm with its place and times. A key of a newer SDK is passed over. */
    @Test
    fun readBack() = runTest {
        Database.Schema.create(driver)
        val place = Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 900)
        val state = State(enabled = true, alarm = RaisedAlarm("sos-injury", 1000, place, triedAt = 1100))
        StateStore.create(driver).update { state }
        assertEquals(state, StateStore.create(driver).state.value)
        Database(driver).stateQueries.saveState("""{"enabled":true,"someNewKey":3}""")
        assertEquals(State(enabled = true), StateStore.create(driver).state.value)
    }
}
