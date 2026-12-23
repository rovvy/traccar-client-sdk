package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.traccar.client.db.Database

/** Another person signs in on the phone: what the one before left in the engine goes, and only then. */
class ClearOtherDeviceTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private val queue = DatabaseQueue(driver)
    private lateinit var states: StateStore

    @BeforeTest
    fun open() {
        Database.Schema.create(driver)
        Log.store = LogStore(driver)
        resetStatus()
    }

    @AfterTest
    fun close() {
        Log.store = null
        resetStatus()
        driver.close()
    }

    /** A tracker of rider "A" with a position not sent, a log line and a last location. */
    private suspend fun trackerOfA(enabled: Boolean = false): Tracker {
        val fix = Position(latitude = 45.8, longitude = 24.15, time = 1_700_000_000_000)
        states = StateStore.create(driver)
        states.update { State(enabled = enabled, lastAcceptedLocation = fix) }
        queue.enqueue(fix)
        Log.store!!.insert("Tracker start https://example.org A")
        updateStatus { it.copy(lastLatitude = 45.8, lastLongitude = 24.15, lastPositionTime = fix.time, pending = 1) }
        return Tracker(
            config = Config("https://example.org", "A"),
            stateStore = states,
            locationSource = object : LocationSource {
                override val positions = emptyFlow<Position>()
                override suspend fun fetchOnce(): Position? = null
            },
            batteryProcessor = { it },
            uploader = object : Uploader {
                override suspend fun upload(position: Position) = false
            },
            queue = queue,
            componentScope = ComponentCoroutineScope(),
        )
    }

    /** Another ID: the waiting positions, the log, the last location and the status are gone. */
    @Test
    fun anotherIdClears() = runTest {
        assertTrue(trackerOfA().clearOtherDevice("B"))
        assertEquals(0, queue.count())
        assertEquals(emptyList(), Log.store!!.all())
        assertNull(states.state.value.lastAcceptedLocation)
        assertNull(StateStore.create(driver).state.value.lastAcceptedLocation, "also as kept on the phone")
        assertEquals(TrackerStatus(pending = 0), trackerStatus.value)
    }

    /** The same ID again: everything stays, the waiting positions too. */
    @Test
    fun sameIdKeeps() = runTest {
        assertFalse(trackerOfA().clearOtherDevice("A"))
        assertEquals(1, queue.count())
        assertEquals(1, Log.store!!.all().size)
        assertEquals(45.8, states.state.value.lastAcceptedLocation?.latitude)
    }

    /** Tracking is on: nothing is cleared under it. */
    @Test
    fun neverWhileTracking() = runTest {
        assertFalse(trackerOfA(enabled = true).clearOtherDevice("B"))
        assertEquals(1, queue.count())
    }
}
