package org.traccar.client

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

/** An alarm (an SOS) is kept and sent until the server takes it, on the test's own clock: seconds since the start. */
@OptIn(ExperimentalCoroutinesApi::class)
class AlarmSenderTest {

    private class Try(val second: Long, val position: Position)

    private val start = 1_800_000_000_000L
    private val online = MutableStateFlow(true)
    private val tries = mutableListOf<Try>()
    private val told = mutableListOf<RaisedAlarm>()
    private var saved = State() // what the phone keeps when the app ends
    private var fix: (now: Long) -> Position? = { place(it) }

    /** Whether the server takes a try (false: it refuses), null: no answer. */
    private var answer: () -> Boolean? = { true }

    @BeforeTest
    fun reset() = resetStatus()

    private fun place(time: Long, accuracy: Double = 5.0) = Position(latitude = 45.8, longitude = 24.15, accuracy = accuracy, time = time)

    private fun TestScope.now() = start + currentTime

    /** The app's process: the state as kept, and the sender on it. */
    private fun TestScope.phone(scope: CoroutineScope = backgroundScope): StateStore {
        val store = StateStore(Json.decodeFromString(Json.encodeToString(saved))) { saved = it }
        AlarmSender(
            stateStore = store,
            locationSource = object : LocationSource {
                override val positions = emptyFlow<Position>()
                override suspend fun fetchOnce() = fix(now())
            },
            batteryProcessor = { it.copy(battery = 80) },
            uploader = object : Uploader {
                override suspend fun upload(position: Position): Boolean {
                    tries += Try(currentTime / 1000, position)
                    val taken = answer()
                    updateStatus { it.copy(noAnswerSince = if (taken == null) 1 else null) }
                    return taken == true
                }
            },
            network = object : NetworkMonitor {
                override val isOnline = online
            },
            listener = { told += it },
            scope = scope,
            now = { now() },
        )
        return store
    }

    private suspend fun TestScope.press(store: StateStore, name: String = "sos-injury"): Long {
        val time = now()
        store.update { it.copy(alarm = RaisedAlarm(name, time)) }
        runCurrent()
        return time
    }

    private fun TestScope.pass(seconds: Int) {
        advanceTimeBy(seconds * 1000L)
        runCurrent()
    }

    private fun seconds() = tries.map { it.second.toInt() }

    /** With signal it goes at once, once: the time it was raised, the place with its own time, the battery. */
    @Test
    fun goesAtOnce() = runTest {
        fix = { place(it - 40_000) }
        val pressed = press(phone())
        pass(3600)
        assertEquals(
            listOf(place(pressed).copy(alarm = "sos-injury", fixTime = pressed - 40_000, battery = 80)),
            tries.map { it.position },
        )
        assertEquals(pressed, saved.alarm?.sentAt)
        assertFalse(saved.alarmWaiting)
        assertEquals(listOf("sos-injury"), told.map { it.name }, "the person is told once")
    }

    /** No network for 10 hours: it is kept, and goes the moment the network is back, with a place at most minutes old. */
    @Test
    fun goesWhenTheNetworkIsBack() = runTest {
        online.value = false
        answer = { null }
        val pressed = press(phone())
        pass(36_000)
        assertTrue(saved.alarmWaiting)
        assertTrue(told.isEmpty())
        pass(50)
        answer = { true }
        online.value = true
        runCurrent()
        val last = tries.last()
        assertEquals(36_050, last.second)
        assertEquals(pressed, last.position.time)
        assertTrue(now() - last.position.fixTime!! in 0..150_000, "its place is ${now() - last.position.fixTime!!} ms old")
        assertEquals(now(), saved.alarm?.sentAt)
    }

    /** The network is back for a moment: what is at hand goes, without first waiting for a place. */
    @Test
    fun aShortSignalIsUsed() = runTest {
        online.value = false
        answer = { null }
        fix = { null }
        press(phone())
        pass(300)
        var asked = 0
        fix = { asked++; null }
        answer = { true }
        online.value = true
        runCurrent()
        assertEquals(300, tries.last().second)
        assertEquals(1, told.size)
        assertEquals(1, asked, "only looked for after it went")
    }

    /** Signal too weak for an answer: tried after 5, 10, 20, then every 30 seconds. */
    @Test
    fun weakSignal() = runTest {
        answer = { null }
        press(phone())
        pass(130)
        assertEquals(listOf(0, 5, 15, 35, 65, 95, 125), seconds())
    }

    /** A server that refuses it is asked less and less often, and no more after 2 hours. */
    @Test
    fun refused() = runTest {
        answer = { false }
        val store = phone()
        press(store)
        pass(1000)
        assertEquals(listOf(0, 5, 15, 35, 75, 155, 315, 615, 915), seconds())
        pass(3 * 3600)
        assertEquals(true, saved.alarm?.dropped)
        val before = tries.size
        pass(3600)
        assertEquals(before, tries.size)
        assertTrue(told.isEmpty())
    }

    /** Refused at the first signal hours later (a busy server): that is no reason to give it up. */
    @Test
    fun refusedLate() = runTest {
        online.value = false
        answer = { null }
        press(phone())
        pass(4 * 3600)
        answer = { false }
        online.value = true
        pass(20)
        assertTrue(saved.alarmWaiting)
        answer = { true }
        pass(60)
        assertFalse(saved.alarmWaiting)
        assertEquals(1, told.size)
    }

    /** The app ends and starts again while it waits: it goes on with the same alarm and the place kept with it. */
    @Test
    fun goesOnAfterARestart() = runTest {
        answer = { null }
        val process = CoroutineScope(coroutineContext + Job())
        val pressed = press(phone(process))
        process.cancel()
        pass(90)
        fix = { null }
        answer = { true }
        phone()
        runCurrent()
        assertEquals(place(pressed).copy(alarm = "sos-injury", fixTime = pressed, battery = 80), tries.last().position)
        assertEquals(now(), saved.alarm?.sentAt)
    }

    /** Hours old but tried until just now, it still goes; not tried for over 2 hours (phone off), it is given up. */
    @Test
    fun givenUpOnlyWhenNotTried() = runTest {
        val hour = 3_600_000L
        val old = RaisedAlarm("sos-lost", start - 10 * hour)
        saved = State(alarm = old.copy(triedAt = start - 2 * hour + 1000))
        phone()
        runCurrent()
        assertEquals(old.time, tries.single().position.time)
        assertFalse(saved.alarm!!.dropped)

        tries.clear()
        saved = State(alarm = old.copy(triedAt = start - 2 * hour - 1000))
        phone()
        pass(3600)
        assertTrue(tries.isEmpty())
        assertTrue(saved.alarm!!.dropped)
    }

    /** No place known: it goes without one, and the place follows as a copy with the same time once the phone has one. */
    @Test
    fun thePlaceFollows() = runTest {
        fix = { null }
        val pressed = press(phone())
        assertEquals(Position(time = pressed, alarm = "sos-injury", battery = 80), tries.single().position)
        assertEquals(1, told.size)
        pass(40)
        assertEquals(1, tries.size, "nothing new to say")
        fix = { place(it) }
        pass(600)
        assertEquals(2, tries.size)
        assertEquals(pressed, tries.last().position.time)
        assertEquals(tries.last().position.fixTime, saved.alarm?.place?.time)
        assertEquals(1, told.size, "the person is not told again")
    }

    /** No place found within 15 minutes after it went: not looked for any longer. */
    @Test
    fun noPlaceForLong() = runTest {
        fix = { null }
        press(phone())
        pass(16 * 60)
        var asked = 0
        fix = { asked++; place(it) }
        pass(600)
        assertEquals(1, tries.size)
        assertEquals(0, asked)
    }

    /** Tracking's own last place counts when the phone gives none, such as with Location just switched off. */
    @Test
    fun trackingsLastPlace() = runTest {
        fix = { throw IllegalStateException("no provider") }
        val store = phone()
        store.update { it.copy(lastAcceptedLocation = place(start - 60_000)) }
        press(store)
        assertEquals(start - 60_000, tries.single().position.fixTime)
    }

    /** A new alarm takes the place of one that waits: only the new one is sent from then on. */
    @Test
    fun aNewOneReplacesIt() = runTest {
        answer = { null }
        val store = phone()
        press(store, "sos-lost")
        pass(7)
        val second = press(store, "sos-injury")
        answer = { true }
        pass(3600)
        assertEquals(listOf<String?>("sos-lost", "sos-lost", "sos-injury", "sos-injury"), tries.map { it.position.alarm })
        assertEquals(second, saved.alarm?.time)
        assertEquals(listOf("sos-injury"), told.map { it.name })
    }

    /** Which of two places goes: the exact one from just before beats a rough new one, but not one from long before. */
    @Test
    fun theBestPlace() {
        val minute = 60_000L
        val alarm = RaisedAlarm("sos", start)
        fun best(vararg places: Position?) = alarm.bestPlace(places.toList(), start)
        val rough = place(start, accuracy = 800.0)
        val exact = place(start - 3 * minute)
        assertEquals(exact, best(rough, exact))
        assertEquals(rough, best(rough, place(start - 10 * minute)))
        assertEquals(place(start), best(place(start), exact))
        assertNull(best(place(start - 16 * minute), null, Position(time = start)))
        assertEquals(exact, best(place(start, accuracy = -1.0), exact), "an iPhone's mark for a place that is not valid")
    }
}
