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
import org.traccar.client.db.Database
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** When a failed send is tried again: the phone says it is online, but the sends fail. */
@OptIn(ExperimentalCoroutinesApi::class)
class UploadRetryTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private val online = MutableStateFlow(true)
    private val tries = mutableListOf<Long>() // when each send was tried, in seconds
    private lateinit var store: StateStore

    @AfterTest
    fun close() = driver.close()

    // the status is one per process: other tests leave theirs behind
    @BeforeTest
    fun reset() = resetStatus()

    /** An engine with one position waiting whose sends all fail: without an answer, or refused by the server. */
    private suspend fun TestScope.failing(paused: Boolean = false, refused: Boolean = false) {
        Database.Schema.create(driver)
        store = StateStore.create(driver)
        store.update { State(enabled = true, paused = paused) }
        TrackerEngine(
            stateStore = store,
            // in memory: the engine then runs on the test's clock alone, and the times are exact
            queue = object : PositionQueue {
                override suspend fun enqueue(position: Position) {}
                override suspend fun peek() = Position(latitude = 45.8, longitude = 24.15, time = 1_700_000_000_000)
                override suspend fun removeFirst() {}
            },
            network = object : NetworkMonitor {
                override val isOnline = online
            },
            locationSource = object : LocationSource {
                override val positions = MutableSharedFlow<Position>()
                override suspend fun fetchOnce(): Position? = null
            },
            signalSources = listOf(object : SignalSource {
                override val signals = emptyFlow<Signal>()
            }),
            processors = emptyList(),
            uploader = object : Uploader {
                override suspend fun upload(position: Position): Boolean {
                    tries += currentTime / 1000
                    updateStatus { it.copy(noAnswerSince = if (refused) null else 1) }
                    return false
                }
            },
            buffer = true,
            scope = backgroundScope,
        )
        runCurrent()
    }

    private fun TestScope.pass(seconds: Int) {
        advanceTimeBy(seconds * 1000L)
        runCurrent()
    }

    /** Moving, no answer: the waits double from 5 s and stop growing at 60 s. */
    @Test
    fun movingWaitsAtMostAMinute() = runTest {
        failing()
        pass(200)
        assertEquals(listOf<Long>(0, 5, 15, 35, 75, 135, 195), tries)
    }

    /** At rest the waits grow past a minute, for the battery; leaving the rest tries at once. */
    @Test
    fun atRestWaitsLongerUntilItEnds() = runTest {
        failing(paused = true)
        pass(320)
        assertEquals(listOf<Long>(0, 5, 15, 35, 75, 155, 315), tries)
        store.update { it.copy(paused = false) }
        runCurrent()
        assertEquals(listOf<Long>(315, 320), tries.takeLast(2), "tried when the phone moves")
    }

    /** A server that refuses (overloaded, an unknown ID) is not asked more often: the waits grow past a minute. */
    @Test
    fun refusedWaitsLonger() = runTest {
        failing(refused = true)
        pass(320)
        assertEquals(listOf<Long>(0, 5, 15, 35, 75, 155, 315), tries)
    }

    /** The network goes and comes back during a wait: tried at once. */
    @Test
    fun networkBackEndsTheWait() = runTest {
        failing()
        pass(80)
        online.value = false
        runCurrent()
        assertEquals(75, tries.last(), "nothing sent without a network")
        online.value = true
        runCurrent()
        assertEquals(80, tries.last(), "tried when the network is back")
    }
}
