package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.traccar.client.db.Database
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

/** The phone's storage is full: the database can be read but not written. Tracking and SOS go on. */
@OptIn(ExperimentalCoroutinesApi::class)
class FullStorageTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private val uncaught = CopyOnWriteArrayList<Throwable>() // on a phone, any of these ends the app
    private val handlerBefore = Thread.getDefaultUncaughtExceptionHandler()

    @BeforeTest
    fun open() {
        resetStatus()
        Database.Schema.create(driver)
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
    }

    @AfterTest
    fun close() {
        Log.store = null
        Thread.setDefaultUncaughtExceptionHandler(handlerBefore)
        driver.close()
    }

    /** Every write fails from now on, deletes too, as on a full disk; reads work. */
    private fun storage(full: Boolean) {
        driver.execute(null, "PRAGMA query_only = ${if (full) "ON" else "OFF"}", 0)
    }

    private fun fix(i: Int) = Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 1_700_000_000_000 + i * 60_000L)

    private fun List<Position>.numbers() = map { ((it.time - 1_700_000_000_000) / 60_000).toInt() }

    /** Positions taken with full storage wait behind the saved ones, and are saved in order once there is room. */
    @Test
    fun positionsWaitInMemory() = runTest {
        val queue = DatabaseQueue(driver)
        repeat(2) { queue.enqueue(fix(it)) }
        storage(full = true)
        for (i in 2..4) queue.enqueue(fix(i))
        assertEquals(5, queue.count())
        assertEquals(listOf(0, 1, 2), queue.peek(3).numbers())
        assertEquals(emptyList(), queue.peek(0).numbers())
        queue.remove(3)
        assertEquals(listOf(3, 4), queue.peek(10).numbers(), "sent ones are not given again, though still in the database")
        storage(full = false)
        queue.enqueue(fix(5))
        queue.remove(1)
        assertEquals(listOf(4, 5), queue.peek(10).numbers())
        assertEquals(listOf(4, 5), DatabaseQueue(driver).peek(10).numbers(), "all in the database again")
    }

    /** A new config ends the send loop in the middle of a write: each position is still there once, or gone if sent. */
    @Test
    fun aCancelledWriteCountsOnce() = runTest {
        var writer: Job? = null
        val queue = DatabaseQueue(object : SqlDriver by driver {
            override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?) =
                driver.execute(identifier, sql, parameters, binders).also { writer?.cancel() }
        })
        suspend fun cancelled(work: suspend () -> Unit) {
            val job = launch(start = CoroutineStart.LAZY) { work() }
            writer = job
            job.join()
            assertTrue(job.isCancelled)
            writer = null
        }
        repeat(4) { queue.enqueue(fix(it)) }
        cancelled { queue.remove(2) }
        assertEquals(listOf(2, 3), queue.peek(10).numbers())
        cancelled { queue.enqueue(fix(4)) }
        queue.enqueue(fix(5))
        assertEquals(listOf(2, 3, 4, 5), queue.peek(10).numbers())
    }

    /** SQLite's own "database or disk is full" (a database at its largest size): nothing thrown, no position lost. */
    @Test
    fun aRealFullDatabase() = runTest {
        driver.execute(null, "PRAGMA max_page_count = 1", 0) // never under its present size: no page can be added
        val queue = DatabaseQueue(driver)
        repeat(500) { queue.enqueue(fix(it)) }
        assertTrue(DatabaseQueue(driver).count() < 500, "the database did fill up")
        assertEquals((0 until 500).toList(), queue.peek(500).numbers())
    }

    /** A ride with full storage: every position is sent, each once, and nothing is thrown that would end the app. */
    @Test
    fun trackingGoesOn() = runTest {
        val store = StateStore.create(driver)
        store.update { State(enabled = true) }
        Log.store = LogStore(driver)
        val positions = MutableSharedFlow<Position>(extraBufferCapacity = 20)
        val sent = CopyOnWriteArrayList<Position>()
        val queue = DatabaseQueue(driver)
        repeat(3) { queue.enqueue(fix(it)) }
        storage(full = true)
        TrackerEngine(
            stateStore = store,
            queue = queue,
            network = object : NetworkMonitor {
                override val isOnline = MutableStateFlow(true)
            },
            locationSource = object : LocationSource {
                override val positions = positions
                override suspend fun fetchOnce(): Position? = null
            },
            signalSources = listOf(object : SignalSource {
                override val signals = emptyFlow<Signal>()
            }),
            processors = listOf(LocationFilter(Config("https://example.org", "test", location = LocationConfig(intervalSeconds = 60)), store)),
            uploader = object : Uploader {
                override suspend fun upload(position: Position) = sent.add(position)
            },
            buffer = true,
            scope = backgroundScope,
        )
        runCurrent()
        for (i in 3..5) positions.emit(fix(i))
        // the queue works on real threads: a little real time in between
        repeat(400) {
            runCurrent()
            if (sent.size < 6) Thread.sleep(5)
        }
        assertEquals((0..5).toList(), sent.numbers())
        assertTrue(uncaught.isEmpty(), "would end the app: $uncaught")
    }

    /** An SOS with full storage goes out, tracking starts and stops, and the log says why nothing was saved. */
    @Test
    fun sosStartAndStop() = runTest {
        val sent = mutableListOf<Position>()
        val tracker = testTracker(driver, cached = fix(0).copy(time = Clock.System.now().toEpochMilliseconds())) { sent.add(it) }
        Log.store = LogStore(driver)
        storage(full = true)
        assertFalse(ConfigStore(driver).save(tracker.config))
        tracker.start()
        assertTrue(tracker.state.value.enabled)
        assertTrue(tracker.requestPosition("sos-injury"))
        tracker.stop()
        assertFalse(tracker.state.value.enabled)
        assertEquals(listOf<String?>("sos-injury"), sent.map { it.alarm })
        // the log is written beside: wait for its last line
        repeat(400) { if (tracker.getLogs().none { it.message == "Tracker stop" }) Thread.sleep(5) }
        assertTrue(tracker.getLogs().any { it.message.startsWith("Phone storage: saving fails") })
        tracker.clearLogs()
        assertTrue(tracker.getLogs().isEmpty())
        assertTrue(uncaught.isEmpty(), "would end the app: $uncaught")
    }
}
