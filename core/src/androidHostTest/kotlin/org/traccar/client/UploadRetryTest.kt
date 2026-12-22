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
import kotlin.test.assertTrue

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
        val queue = DatabaseQueue(driver)
        queue.enqueue(Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = 1_700_000_000_000))
        TrackerEngine(
            stateStore = store,
            queue = queue,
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
        settle()
    }

    /** The queue and state store work on Dispatchers.IO (real threads): run, wait a little real time, run again. */
    private fun TestScope.settle() {
        repeat(5) {
            runCurrent()
            Thread.sleep(10)
        }
        runCurrent()
    }

    private fun TestScope.pass(seconds: Int) = repeat(seconds) {
        advanceTimeBy(1000)
        runCurrent()
        Thread.sleep(2)
    }

    private fun lastGap() = tries.last() - tries[tries.size - 2]

    /** Moving, no answer: the waits double from 5 s and stop growing at 60 s. */
    @Test
    fun movingWaitsAtMostAMinute() = runTest {
        failing()
        pass(400)
        assertTrue(tries.size >= 8, "tries: $tries")
        assertTrue(tries[1] - tries[0] in 5..7, "the first wait is short: $tries")
        assertTrue(lastGap() in 60..63, "tries: $tries")
    }

    /** At rest the waits grow past a minute, for the battery; leaving the rest tries at once. */
    @Test
    fun atRestWaitsLongerUntilItEnds() = runTest {
        failing(paused = true)
        pass(330)
        assertTrue(lastGap() >= 150, "tries: $tries")
        val before = tries.size
        store.update { it.copy(paused = false) }
        settle()
        assertEquals(before + 1, tries.size, "tried when the phone moves: $tries")
    }

    /** A server that refuses (overloaded, an unknown ID) is not asked more often: the waits grow past a minute. */
    @Test
    fun refusedWaitsLonger() = runTest {
        failing(refused = true)
        pass(330)
        assertTrue(lastGap() >= 150, "tries: $tries")
    }

    /** The network goes and comes back during a wait: tried at once, and the next wait is the short first one. */
    @Test
    fun networkBackEndsTheWait() = runTest {
        failing()
        pass(80)
        val before = tries.size
        online.value = false
        settle()
        assertEquals(before, tries.size, "nothing sent without a network")
        online.value = true
        settle()
        assertEquals(before + 1, tries.size, "tried when the network is back: $tries")
        pass(8)
        assertEquals(before + 2, tries.size, "the waits start again from 5 s: $tries")
    }
}
