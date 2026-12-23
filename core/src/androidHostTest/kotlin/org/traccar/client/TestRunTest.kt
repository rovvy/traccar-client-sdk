package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A test of tracking stops by itself: after the positions it needs, or when its time is over. On the test's own clock. */
@OptIn(ExperimentalCoroutinesApi::class)
class TestRunTest {

    private val minute = 60_000L
    private val begin = 1_700_000_000_000 // the phone's time when the test's clock is at 0
    private val fixes = MutableSharedFlow<Position>(extraBufferCapacity = 100)
    private val online = MutableStateFlow(true)
    private val waiting = ArrayDeque<Position>()
    private val requests = mutableListOf<Int>() // positions in each request the server took
    private var takes = true
    private lateinit var store: StateStore

    @BeforeTest
    fun reset() = resetStatus()

    /** An engine in a test of three positions within 30 minutes. */
    private fun TestScope.engine(buffer: Boolean = true) {
        store = StateStore(State(enabled = true, test = TestRun(3, until = begin + 30 * minute))) {}
        TrackerEngine(
            stateStore = store,
            queue = object : PositionQueue {
                override suspend fun enqueue(position: Position) = waiting.addLast(position)
                override suspend fun peek() = waiting.firstOrNull()
                override suspend fun peek(limit: Int) = waiting.take(limit)
                override suspend fun removeFirst() { waiting.removeFirstOrNull() }
                override suspend fun count() = waiting.size
            },
            network = object : NetworkMonitor {
                override val isOnline = online
            },
            locationSource = object : LocationSource {
                override val positions = fixes
                override suspend fun fetchOnce(): Position? = null
            },
            signalSources = listOf(object : SignalSource {
                override val signals = emptyFlow<Signal>()
            }),
            processors = emptyList(),
            uploader = object : Uploader {
                override suspend fun upload(position: Position) = upload(listOf(position)) == 1
                override suspend fun upload(positions: List<Position>): Int {
                    if (!takes) return 0
                    requests += positions.size
                    return positions.size
                }
            },
            buffer = buffer,
            batchSize = 50,
            scope = backgroundScope,
            now = { begin + currentTime },
        )
        runCurrent()
    }

    /** The phone gives a fix, or without a [place] a heartbeat, now and at each of the next minutes. */
    private fun TestScope.fixes(count: Int, place: Boolean = true) = repeat(count) {
        val time = begin + currentTime
        fixes.tryEmit(if (place) Position(latitude = 45.8, longitude = 24.15, time = time) else Position(time = time))
        advanceTimeBy(minute)
        runCurrent()
    }

    private fun status() = trackerStatus.value.let { it.enabled to it.testTaken }

    /** Three positions taken: tracking stops and nothing more is sent. The status tells it from a test that failed. */
    @Test
    fun stopsAfterItsPositions() = runTest {
        engine()
        fixes(2)
        assertEquals(true to 2, status())
        fixes(3)
        assertEquals(false to 3, status())
        assertEquals(listOf(1, 1, 1), requests)
        assertFalse(store.state.value.enabled)
    }

    /** The same without the buffer, where each position is sent once. */
    @Test
    fun countsWithoutTheBuffer() = runTest {
        engine(buffer = false)
        fixes(5)
        assertEquals(false to 3, status())
        assertEquals(3, requests.size)
    }

    /** Without internet more positions wait than the test needs: only three go once it is back, the others are dropped. */
    @Test
    fun sendsNoMoreThanItNeeds() = runTest {
        online.value = false
        engine()
        fixes(10)
        assertEquals(10, waiting.size)
        online.value = true
        runCurrent()
        assertEquals(listOf(3), requests)
        assertEquals(false to 3, status())
        assertTrue(waiting.isEmpty())
    }

    /** Heartbeats without a place are no proof that tracking works: they do not count, and the test ends with its time. */
    @Test
    fun aHeartbeatWithoutAPlaceDoesNotCount() = runTest {
        engine()
        fixes(30, place = false)
        assertEquals(30, requests.size)
        assertEquals(true to 0, status())
        fixes(1, place = false)
        assertEquals(false to 0, status())
    }

    /** At rest without a fix each heartbeat repeats the last known place, with its old time: it counts once. */
    @Test
    fun anOldPlaceCountsOnce() = runTest {
        engine()
        val old = Position(latitude = 45.8, longitude = 24.15, time = 1)
        repeat(3) {
            fixes.tryEmit(old)
            runCurrent()
        }
        assertEquals(3, requests.size)
        assertEquals(true to 1, status())
        fixes(2)
        assertEquals(false to 3, status())
        assertEquals(TestRun(3, 0, taken = 1, newestPlace = 1), TestRun(3, 0).plus(listOf(old, old)), "in one request too")
    }

    /** Nothing gets through: the test ends with its time, and what waits is not sent later. */
    @Test
    fun nothingGetsThrough() = runTest {
        takes = false
        engine()
        fixes(31)
        assertEquals(false to 0, status())
        takes = true
        fixes(10)
        assertEquals(emptyList(), requests)
    }

    /** Stopped by hand halfway: what waits still goes, as after any stop, but no more than the test needs. */
    @Test
    fun stoppedByHand() = runTest {
        engine()
        fixes(1)
        online.value = false
        fixes(5)
        store.update { it.copy(enabled = false) }
        online.value = true
        runCurrent()
        assertEquals(listOf(1, 2), requests)
        assertTrue(waiting.isEmpty())
    }

    /** Its time ran out while the app was closed: it does not count as tracking any more. Tracking for good always does. */
    @Test
    fun overWhileTheAppWasClosed() {
        val test = State(enabled = true, test = TestRun(3, until = begin))
        assertEquals(listOf(true, false), listOf(begin - 1, begin).map(test::isTracking))
        assertEquals(listOf(true, false), listOf(State(enabled = true), State()).map { it.isTracking(begin) })
    }

    /** The tracker starts a test and turns it into tracking for good, which no test ends; both are kept with the state. */
    @Test
    fun startsAndGoesOnForGood() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        var kept = ""
        val tracker = testTracker(driver, states = StateStore(State()) { kept = Json.encodeToString(it) })
        tracker.startTest(3)
        val state = Json.decodeFromString<State>(kept)
        assertTrue(state.enabled)
        assertEquals(TestRun(3, state.test!!.until), state.test)
        assertFalse(state.forGood)
        tracker.start()
        assertTrue(tracker.state.value.forGood)
        tracker.startTest(3)
        assertEquals(State(enabled = true), Json.decodeFromString(kept))
        driver.close()
    }
}
