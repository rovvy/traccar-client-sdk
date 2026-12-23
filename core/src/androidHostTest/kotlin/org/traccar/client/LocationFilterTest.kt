package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.test.runTest
import org.traccar.client.db.Database
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The filter that decides which fixes are kept (time OR distance OR angle since the last kept one). */
class LocationFilterTest {

    private val drivers = mutableListOf<JdbcSqliteDriver>()

    @AfterTest
    fun close() = drivers.forEach { it.close() }

    private suspend fun filter(location: LocationConfig): LocationFilter {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { drivers += it }
        Database.Schema.create(driver)
        val state = StateStore.create(driver)
        return LocationFilter(Config(serverUrl = "https://example.org", deviceId = "test", location = location), state)
    }

    private fun fix(seconds: Long, north: Double = 0.0) =
        Position(latitude = 45.8 + north, longitude = 24.15, accuracy = 5.0, time = seconds * 1000)

    /** Interval only (distance 0): a fix 60 s after the last kept one is kept, one at 30 s is dropped. */
    @Test
    fun intervalOnlyKeepsAFixPerInterval() = runTest {
        val f = filter(LocationConfig(intervalSeconds = 60, distanceMeters = 0))
        assertNotNull(f.process(fix(0)), "the first fix is always kept")
        assertNull(f.process(fix(30)), "30 s after the last kept fix: dropped")
        assertNotNull(f.process(fix(60)), "60 s after: kept")
    }

    /** Dropped fixes get no log line each (an iPhone gives one a second): the next kept one says how many there were. */
    @Test
    fun droppedFixesAreCountedInOneLine() = runTest {
        val f = filter(LocationConfig(intervalSeconds = 60, distanceMeters = 0))
        Log.store = LogStore(drivers.last())
        try {
            Log.clear() // lines other tests left waiting
            for (second in 0L..120L) f.process(fix(second))
            val from = "45.8,24.15 (0 m from the last, ±5 m), 54 dropped before it"
            assertEquals(
                listOf("Location accepted 45.8,24.15 (±5 m)", "Location accepted $from", "Location accepted $from"),
                Log.all().map { it.message },
            )
        } finally {
            Log.store = null
        }
    }

    /** A fix that comes a little early is kept (up to a tenth of the interval, at most 5 s), so the gap does not double. */
    @Test
    fun aSlightlyEarlyFixIsKept() = runTest {
        val f = filter(LocationConfig(intervalSeconds = 60, distanceMeters = 0))
        assertNotNull(f.process(fix(0)))
        assertNotNull(f.process(Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 58_500)), "58.5 s: kept")
        assertNull(f.process(Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 58_500 + 54_000)), "54 s later: dropped")
        assertNotNull(f.process(Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 58_500 + 55_000)), "55 s later: kept")
    }

    /** A short interval gets a smaller tolerance: 5 s accepts from 4.5 s, not earlier. */
    @Test
    fun theToleranceIsATenthOfAShortInterval() = runTest {
        val f = filter(LocationConfig(intervalSeconds = 5, distanceMeters = 0))
        assertNotNull(f.process(fix(0)))
        assertNull(f.process(Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 4_400)), "4.4 s: dropped")
        assertNotNull(f.process(Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 4_500)), "4.5 s: kept")
    }

    /** Distance: a fix 300 m away is kept before the interval is up. */
    @Test
    fun distanceKeepsAFarFixEarly() = runTest {
        val f = filter(LocationConfig(intervalSeconds = 60, distanceMeters = 250))
        assertNotNull(f.process(fix(0)))
        assertNull(f.process(fix(10, north = 0.0009)), "about 100 m: dropped")
        assertNotNull(f.process(fix(20, north = 0.0027)), "about 300 m: kept")
    }

    /** A heartbeat (no coordinates) always passes. */
    @Test
    fun heartbeatAlwaysPasses() = runTest {
        val f = filter(LocationConfig(intervalSeconds = 60, distanceMeters = 0))
        assertNotNull(f.process(fix(0)))
        assertNotNull(f.process(Position(time = 1000, heartbeat = true)))
    }

    /** A rest that began without a fix: the first heartbeat with a place is the rest spot, later ones do not move it. */
    @Test
    fun aHeartbeatMarksTheRestSpot() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { drivers += it }
        Database.Schema.create(driver)
        val states = StateStore.create(driver)
        val f = LocationFilter(Config("https://example.org", "test", LocationConfig(intervalSeconds = 60, distanceMeters = 0)), states)
        f.process(fix(0))
        states.update { it.copy(paused = true) }
        f.process(Position(time = 200_000, heartbeat = true))
        assertEquals(0, states.state.value.lastAcceptedLocation?.time, "one without a place marks nothing")
        f.process(fix(300, north = 0.02).copy(heartbeat = true))
        f.process(fix(600, north = 0.03).copy(heartbeat = true))
        assertEquals(300_000, states.state.value.lastAcceptedLocation?.time)
    }
}
