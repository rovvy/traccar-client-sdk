package org.traccar.client

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** When a failed send is tried again: the phone says it is online, but the sends fail. */
@OptIn(ExperimentalCoroutinesApi::class)
class UploadRetryTest {

    private val online = MutableStateFlow(true)
    private val tries = mutableListOf<Long>() // when each send was tried, in seconds
    private lateinit var store: StateStore

    // the status is one per process: other tests leave theirs behind
    @BeforeTest
    fun reset() = resetStatus()

    /** An engine with one position waiting whose sends all fail: without an answer, or refused by the server. */
    private fun TestScope.failing(paused: Boolean = false, refused: Boolean = false, alarm: RaisedAlarm? = null) {
        store = StateStore(State(enabled = true, paused = paused, alarm = alarm)) {}
        TrackerEngine(
            stateStore = store,
            // in memory, as the state: the engine then runs on the test's clock alone, and the times are exact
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
        pass(10)
        assertEquals(85, tries.last(), "a network that just came back may need a moment: soon again, not after the long wait")
    }

    /** Tracking stopped and started again during a long wait, positions still waiting: tried at once. */
    @Test
    fun aNewStartEndsTheWait() = runTest {
        failing(paused = true)
        pass(160)
        store.update { State(enabled = false) }
        pass(20)
        assertEquals(155, tries.last())
        store.update { State(enabled = true) }
        runCurrent()
        assertEquals(180, tries.last())
    }

    /** An alarm waits: the positions let it go first, 30 seconds at most, and go at once when it is sent. The status says it. */
    @Test
    fun anAlarmGoesFirst() = runTest {
        fun status() = trackerStatus.value.let { it.alarmWaiting to it.alarmSentAt }
        val alarm = RaisedAlarm("sos", 1000, "x")
        failing(alarm = alarm)
        pass(29)
        assertEquals(emptyList(), tries)
        assertEquals(true to null, status())
        store.update { it.copy(alarm = alarm.copy(sentAt = 2000)) }
        runCurrent()
        assertEquals(listOf<Long>(29), tries)
        assertEquals<Pair<Boolean, Long?>>(false to 2000, status(), "its place is still looked for")
        store.update { it.copy(alarm = alarm.copy(sentAt = 2000, done = true)) }
        runCurrent()
        assertEquals(false to null, status())
        store.update { it.copy(alarm = RaisedAlarm("sos", 3000, "x")) }
        pass(5 + 30)
        assertEquals(listOf<Long>(29, 64), tries, "not held back for longer")
    }
}
