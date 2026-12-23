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
import kotlinx.coroutines.delay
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

    private class Try(val second: Int, val position: Position, val deviceId: String)

    private val start = 1_800_000_000_000L
    private val hour = 3_600
    private val online = MutableStateFlow(true)
    private val tries = mutableListOf<Try>()
    private val told = mutableListOf<RaisedAlarm>()
    private var saved = State() // what the phone keeps when the app ends
    private var frozen = 0L // milliseconds the app did not run, which its timers do not count

    /** The phone's GPS: seconds until it has a fix, null: never (it gives up after 30 s); how exact; how often it was asked. */
    private var gps: Int? = 1
    private var accuracy = 5.0
    private var asked = 0
    private var lastKnown: Position? = null

    private var answer: () -> UploadAnswer = { UploadAnswer.TAKEN }
    private var requestSeconds = 0

    @BeforeTest
    fun reset() = resetStatus()

    private fun place(time: Long, accuracy: Double = 5.0) = Position(latitude = 45.8, longitude = 24.15, accuracy = accuracy, time = time)

    private fun TestScope.now() = start + currentTime + frozen

    /** The app's process: the state as kept, and the sender on it. */
    private fun TestScope.phone(scope: CoroutineScope = backgroundScope, listener: AlarmListener = AlarmListener { told += it }): StateStore {
        val store = StateStore(Json.decodeFromString(Json.encodeToString(saved))) { saved = it }
        AlarmSender(
            stateStore = store,
            locationSource = object : LocationSource {
                override val positions = emptyFlow<Position>()
                override suspend fun fetchOnce(): Position? {
                    asked++
                    delay((gps ?: 30) * 1000L)
                    return gps?.let { place(now(), accuracy) }
                }
                override suspend fun lastKnown() = lastKnown
            },
            batteryProcessor = { it.copy(battery = 80) },
            upload = { position, deviceId ->
                tries += Try((currentTime / 1000).toInt(), position, deviceId)
                delay(requestSeconds * 1000L)
                answer()
            },
            network = object : NetworkMonitor {
                override val isOnline = online
            },
            listener = listener,
            scope = scope,
            now = { now() },
        )
        return store
    }

    private suspend fun TestScope.press(store: StateStore, name: String = "sos-injury"): Long {
        val time = now()
        store.update { it.copy(alarm = RaisedAlarm(name, time, "rider-1")) }
        runCurrent()
        return time
    }

    private fun TestScope.pass(seconds: Int) {
        advanceTimeBy(seconds * 1000L)
        runCurrent()
    }

    private fun seconds() = tries.map { it.second }
    private fun fixTimes() = tries.map { it.position.fixTime }

    /** With a place at hand it goes at once, once: the time it was raised, the place with its own time, the battery, whose it is. */
    @Test
    fun goesAtOnce() = runTest {
        lastKnown = place(now() - 40_000)
        val pressed = press(phone())
        pass(hour)
        assertEquals(listOf(place(pressed).copy(alarm = "sos-injury", fixTime = pressed - 40_000, battery = 80)), tries.map { it.position })
        assertEquals(listOf(0), seconds())
        assertEquals("rider-1", tries.single().deviceId)
        assertEquals(pressed, saved.alarm?.sentAt)
        assertFalse(saved.alarmOpen)
        assertEquals(listOf("sos-injury"), told.map { it.name }, "the person is told once")
        assertEquals(0, asked, "no GPS needed")
    }

    /** No place at hand: it waits a moment for GPS, 5 seconds at most, then goes without a place, which follows once found. */
    @Test
    fun waitsAMomentForAPlace() = runTest {
        gps = 3
        press(phone())
        pass(60)
        assertEquals(listOf(3), seconds())
        assertEquals(start + 3000, fixTimes().single())

        tries.clear()
        gps = 20
        val pressed = press(phone())
        pass(6)
        assertEquals(listOf(65), seconds())
        assertEquals(Position(time = pressed, alarm = "sos-injury", battery = 80), tries.single().position)
        assertEquals(2, told.size, "told that it was sent")
        assertFalse(saved.alarmWaiting)
        assertTrue(saved.busy, "the phone keeps the app running until the place went too")
        pass(60)
        assertEquals(listOf(65, 85), seconds())
        assertEquals(pressed, tries.last().position.time)
        assertEquals(start + 85_000, tries.last().position.fixTime)
        assertFalse(saved.busy)
        assertEquals(2, told.size, "not told again")
    }

    /** Only an older place at hand: it goes with that one after the moment for GPS, and the fresh one follows. */
    @Test
    fun anOldPlaceFirst() = runTest {
        lastKnown = place(start - 240_000)
        gps = 20
        requestSeconds = 3
        press(phone())
        pass(29)
        assertTrue(saved.alarm!!.placeWaits, "the fresh one is on its way")
        assertTrue(saved.alarm!!.withPlace, "the server has the older one")
        pass(30)
        assertEquals(listOf(5, 28), seconds())
        assertEquals(listOf<Long?>(start - 240_000, start + 28_000), fixTimes())
    }

    /** Only a rough place at hand, such as from the mobile network: it goes with that one, and an exact one follows, or alone when GPS is quick. */
    @Test
    fun aRoughPlaceFirst() = runTest {
        lastKnown = place(start, accuracy = 2500.0)
        gps = 20
        val store = phone()
        press(store)
        pass(60)
        assertEquals(listOf(5 to 2500.0, 25 to 5.0), tries.map { it.second to it.position.accuracy })
        assertFalse(saved.busy)

        tries.clear()
        gps = 3
        press(store)
        pass(60)
        assertEquals(listOf(63 to 5.0), tries.map { it.second to it.position.accuracy })
    }

    /** Sent without a place: a rough one found then goes too, a second rough one does not, and the search goes on for an exact one. */
    @Test
    fun aRoughPlaceFollows() = runTest {
        gps = 20
        accuracy = 2500.0
        press(phone())
        pass(120)
        assertEquals(listOf(5 to null, 25 to 2500.0), tries.map { it.second to it.position.accuracy })
        accuracy = 5.0
        pass(60)
        assertEquals(5.0, tries.last().position.accuracy)
        assertEquals(3, tries.size)
        assertFalse(saved.busy)
        assertEquals(1, told.size)
    }

    /** A place found while the request without one is on its way is not lost: it follows. */
    @Test
    fun aPlaceFoundDuringTheRequest() = runTest {
        gps = 8
        requestSeconds = 10
        press(phone())
        pass(16)
        assertFalse(saved.alarm!!.withPlace, "the server does not have it yet")
        gps = null
        pass(60)
        assertTrue(saved.alarm!!.withPlace)
        assertEquals(listOf<Pair<Int, Long?>>(5 to null, 15 to start + 8000), tries.map { it.second to it.position.fixTime })
    }

    /** Tracking's own last place counts when the phone gives none, such as with Location just switched off. */
    @Test
    fun trackingsLastPlace() = runTest {
        gps = null
        val store = phone()
        store.update { it.copy(lastAcceptedLocation = place(start - 60_000)) }
        press(store)
        assertEquals(listOf<Long?>(start - 60_000), fixTimes())
    }

    /** No network for 10 hours: it is kept, and goes the moment the network is back; meanwhile GPS is used less and less. */
    @Test
    fun goesWhenTheNetworkIsBack() = runTest {
        online.value = false
        answer = { UploadAnswer.NONE }
        gps = 10
        val pressed = press(phone())
        pass(hour)
        val firstHour = asked
        assertTrue(firstHour in 10..20, "$firstHour times GPS in the first hour")
        assertTrue(tries.size in 25..35, "${tries.size} tries in the first hour, in case the phone is wrong about the network")
        pass(9 * hour + 50)
        assertTrue(asked - firstHour < 60, "${asked - firstHour} times GPS in the 9 hours after")
        assertTrue(saved.alarmWaiting)
        assertTrue(told.isEmpty())
        answer = { UploadAnswer.TAKEN }
        online.value = true
        runCurrent()
        val sent = tries.last()
        assertEquals(10 * hour + 50, sent.second)
        assertEquals(pressed, sent.position.time)
        assertTrue(now() - sent.position.fixTime!! < 20 * 60_000, "its place is ${(now() - sent.position.fixTime!!) / 1000} s old")
        assertEquals(now(), saved.alarm?.sentAt)
        pass(30)
        assertTrue(now() - tries.last().position.fixTime!! < 60_000, "a fresh place follows")
        assertFalse(saved.alarmOpen)
    }

    /** The network is back for a moment while GPS looks: what is at hand goes at once. */
    @Test
    fun aShortSignalIsUsed() = runTest {
        online.value = false
        answer = { UploadAnswer.NONE }
        gps = null
        press(phone())
        pass(300)
        answer = { UploadAnswer.TAKEN }
        online.value = true
        runCurrent()
        assertEquals(300, tries.last().second)
        assertEquals(1, told.size)
    }

    /** Signal too weak for an answer: tried after 5, 10, 20, then every 30 seconds; when the network was gone and is back, at once and soon again. */
    @Test
    fun weakSignal() = runTest {
        lastKnown = place(now())
        answer = { UploadAnswer.NONE }
        press(phone())
        pass(130)
        assertEquals(listOf(0, 5, 15, 35, 65, 95, 125), seconds())
        online.value = false
        pass(10)
        online.value = true
        pass(16)
        assertEquals(listOf(140, 145, 155), seconds().drop(7))
    }

    /** A server that refuses it is asked less and less often, and no more after 2 hours: the person is told that it was not sent. */
    @Test
    fun refused() = runTest {
        lastKnown = place(now())
        answer = { UploadAnswer.REFUSED }
        press(phone())
        pass(1000)
        assertEquals(listOf(0, 5, 15, 35, 75, 155, 315, 615, 915), seconds())
        assertTrue(told.isEmpty())
        pass(3 * hour)
        assertEquals(listOf(true), told.map { it.dropped })
        assertFalse(saved.busy)
        val before = tries.size
        pass(hour)
        assertEquals(before, tries.size)
    }

    /** A server that cannot take it now is asked every minute, for as long as it takes. */
    @Test
    fun busyForHours() = runTest {
        answer = { UploadAnswer.BUSY }
        press(phone())
        pass(5 * hour)
        assertTrue(saved.alarmWaiting)
        assertEquals(60, seconds().takeLast(2).let { (before, last) -> last - before })
        answer = { UploadAnswer.TAKEN }
        pass(60)
        assertEquals(listOf(false), told.map { it.dropped })
    }

    /** The first answer after hours without one is a refusal: that is no reason to give up, nor to wait long. */
    @Test
    fun refusedLate() = runTest {
        answer = { UploadAnswer.NONE }
        press(phone())
        pass(4 * hour)
        val before = tries.size
        answer = { UploadAnswer.REFUSED }
        while (tries.size == before) pass(1)
        answer = { UploadAnswer.TAKEN }
        pass(60)
        assertEquals(5, tries[before + 1].second - tries[before].second)
        assertEquals(listOf(false), told.map { it.dropped })
    }

    /** The app ends and starts again while it waits: it goes on with the same alarm and the place kept with it. */
    @Test
    fun goesOnAfterARestart() = runTest {
        answer = { UploadAnswer.NONE }
        val process = CoroutineScope(coroutineContext + Job())
        val pressed = press(phone(process))
        pass(30)
        process.cancel()
        pass(300)
        gps = null
        answer = { UploadAnswer.TAKEN }
        tries.clear()
        phone()
        runCurrent()
        assertEquals(listOf(place(pressed).copy(alarm = "sos-injury", fixTime = start + 1000, battery = 80)), tries.map { it.position })
        assertEquals(now(), saved.alarm?.sentAt)
    }

    /** The phone was off, or kept the app from running, for most of a day: it still goes, with the time it was raised. After a day it is given up. */
    @Test
    fun keptForADay() = runTest {
        saved = State(alarm = RaisedAlarm("sos-lost", start - 23 * hour * 1000L, "rider-1"))
        phone()
        runCurrent()
        assertEquals(start - 23 * hour * 1000L, tries.single().position.time)

        answer = { UploadAnswer.NONE }
        press(phone())
        pass(60)
        tries.clear()
        frozen = 23 * hour * 1000L
        pass(30)
        assertEquals(1, tries.size)
        frozen = 24 * hour * 1000L
        pass(30)
        assertEquals(1, tries.size)
        assertEquals(listOf(false, true), told.map { it.dropped })
    }

    /** The phone's clock was set back after it was raised: that does not hold it up. */
    @Test
    fun theClockWasSetBack() = runTest {
        saved = State(alarm = RaisedAlarm("sos-lost", start + hour * 1000L, "rider-1"))
        gps = null
        phone()
        pass(5)
        assertEquals(1, tries.size)
    }

    /** It went without a place and the signal is gone: the place found then is kept, over a restart too, and goes hours later. */
    @Test
    fun aPlaceFoundWithoutSignal() = runTest {
        gps = null
        val process = CoroutineScope(coroutineContext + Job())
        val pressed = press(phone(process))
        pass(10)
        assertEquals(listOf(5), seconds())
        online.value = false
        answer = { UploadAnswer.NONE }
        gps = 1
        pass(60)
        val found = saved.alarm!!.place!!.time
        assertFalse(saved.alarm!!.withPlace, "the server does not have it yet")
        pass(hour)
        process.cancel()
        phone()
        pass(hour / 2)
        assertTrue(saved.busy)
        answer = { UploadAnswer.TAKEN }
        online.value = true
        runCurrent()
        assertTrue(saved.alarm!!.withPlace)
        assertEquals(found, tries.last().position.fixTime)
        assertEquals(pressed, tries.last().position.time)
        assertFalse(saved.busy)
        assertEquals(1, told.size)
    }

    /** The place that follows is refused for hours: given up without telling the person anything, as the alarm did go. */
    @Test
    fun thePlaceIsRefused() = runTest {
        gps = 20
        press(phone())
        pass(6)
        answer = { UploadAnswer.REFUSED }
        pass(3 * hour)
        assertFalse(saved.busy)
        assertEquals(listOf(false), told.map { it.dropped })
    }

    /** No good place found within 15 minutes after it went: not looked for any longer. */
    @Test
    fun noPlaceForLong() = runTest {
        gps = null
        press(phone())
        pass(14 * 60)
        assertTrue(saved.busy)
        pass(3 * 60)
        assertFalse(saved.busy)
        val before = asked
        gps = 1
        pass(600)
        assertEquals(1, tries.size)
        assertEquals(before, asked)
    }

    /** A new alarm takes the place of one that waits, at once also while a request of that one stalls: only the new one is sent from then on. */
    @Test
    fun aNewOneReplacesIt() = runTest {
        lastKnown = place(now())
        answer = { UploadAnswer.NONE }
        requestSeconds = 75
        val store = phone()
        press(store, "sos-lost")
        pass(7)
        requestSeconds = 0
        answer = { UploadAnswer.TAKEN }
        val second = press(store, "sos-injury")
        pass(hour)
        assertEquals(listOf<Pair<Int, String?>>(0 to "sos-lost", 7 to "sos-injury"), tries.map { it.second to it.position.alarm })
        assertEquals(second, saved.alarm?.time)
        assertEquals(listOf("sos-injury"), told.map { it.name })
    }

    /** The notice cannot be shown: the alarm counts as sent all the same. */
    @Test
    fun tellingFails() = runTest {
        press(phone(listener = { throw IllegalStateException("no notices") }))
        pass(60)
        assertEquals(1, tries.size)
        assertFalse(saved.busy)
    }

    /** What a server's answer means for an alarm: a 4xx is a no, except "later" and "too many"; anything else is "not now". */
    @Test
    fun answers() {
        fun codes(answer: UploadAnswer) = listOf(200, 204, 302, 400, 403, 404, 408, 429, 500, 503).filter { UploadAnswer.of(it) == answer }
        assertEquals(listOf(200, 204), codes(UploadAnswer.TAKEN))
        assertEquals(listOf(400, 403, 404), codes(UploadAnswer.REFUSED))
        assertEquals(listOf(302, 408, 429, 500, 503), codes(UploadAnswer.BUSY))
    }

    /** Which of two places goes: the exact one from just before beats a rough new one, but not one from long before. */
    @Test
    fun theBestPlace() {
        val minute = 60_000L
        val alarm = RaisedAlarm("sos", start, "rider-1")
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
