package org.traccar.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

/** The iPhone's notice that tracking has stopped, and what keeps an iPhone awake: the rules, without a phone. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoppedNoticeTest {

    private val noWords = NoticeTexts("", "", "", "", "", "", "", "", "", "", "", "", "")
    private val texts = noWords.copy(
        blockedTitle = "Tracking has stopped", blockedText = "Open the app.", locationOffTitle = "Location is off", locationOffText = "Turn it on.",
    )

    /** It speaks of tracking for good only, and says why when the phone's Location is off; without words there is none. */
    @Test
    fun whatItSays() {
        val on = State(enabled = true)
        assertEquals("Tracking has stopped" to "Open the app.", stoppedNotice(on, TrackerStatus(), texts))
        assertEquals("Location is off" to "Turn it on.", stoppedNotice(on, TrackerStatus(locationOff = true), texts))
        assertNull(stoppedNotice(State(), TrackerStatus(), texts), "tracking is off")
        assertNull(stoppedNotice(on.copy(test = TestRun(3, until = 1)), TrackerStatus(), texts), "a test ends by itself")
        assertNull(stoppedNotice(on, TrackerStatus(), null))
        assertNull(stoppedNotice(on, TrackerStatus(), noWords))
    }

    private fun TestScope.minute() = currentTime / 60_000

    /** Planned at once and moved on every 5 minutes, long before the 20 it is planned ahead; ended, it is left alone. */
    @Test
    fun movedOnWhileTheAppRuns() = runTest {
        val planned = mutableListOf<Long>()
        val job = launch { keepAhead(MutableSharedFlow<Unit>(), now = { currentTime }) { planned += minute() } }
        delay(16.minutes)
        job.cancel()
        delay(60.minutes)
        assertEquals(listOf(0L, 5L, 10L, 15L), planned)
    }

    /** The timer of a sleeping phone is late: a sign of life moves it on too, but no more often than the timer would. */
    @Test
    fun aSignOfLifeMovesItOn() = runTest {
        val planned = mutableListOf<Long>()
        val signs = MutableSharedFlow<Unit>()
        var slept = 0L // what the timer did not count
        val job = launch { keepAhead(signs, now = { currentTime + slept }) { planned += currentTime / 1000 } }
        suspend fun sign() {
            delay(10.seconds)
            signs.emit(Unit)
            delay(1.seconds) // it is looked at
        }
        sign()
        slept = 6 * 60_000
        repeat(2) { sign() }
        job.cancel()
        assertEquals(listOf(0L, 21L), planned)
    }

    /** With tracking off an open alarm keeps the location updates on, as at rest, until nothing is left to do for it. */
    @Test
    fun anOpenAlarmKeepsThePhoneAwake() {
        val alarm = RaisedAlarm("sos", time = 1, deviceId = "a")
        assertEquals(LocationMode.Off, State().awakeMode())
        assertEquals(LocationMode.Stationary, State(alarm = alarm).awakeMode())
        assertEquals(LocationMode.Stationary, State(alarm = alarm.copy(sentAt = 2)).awakeMode(), "its place is looked for")
        assertEquals(LocationMode.Off, State(alarm = alarm.copy(sentAt = 2, done = true)).awakeMode())
        assertEquals(LocationMode.Active, State(enabled = true, alarm = alarm).awakeMode())
    }
}
