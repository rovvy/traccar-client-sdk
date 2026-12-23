package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.traccar.client.db.Database
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/** What the app asks of the tracker for an alarm (an SOS): one position sent now, or an alarm raised and kept. */
@OptIn(ExperimentalCoroutinesApi::class)
class AlarmPositionTest {

    private val drivers = mutableListOf<JdbcSqliteDriver>()

    @AfterTest
    fun close() = drivers.forEach { it.close() }

    private fun minutes(n: Int) = n.minutes.inWholeMilliseconds
    private fun fix(time: Long) = Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = time)

    private suspend fun tracker(cached: Position, sent: MutableList<Position>, states: StateStore? = null): Tracker {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { drivers += it }
        Database.Schema.create(driver)
        return testTracker(driver, cached = cached, states = states) { sent.add(it) }
    }

    /** Two alarms with the same last known location go out with two times, so a server takes both; the place's own time goes along. */
    @Test
    fun twoAlarmsWithOneCachedFixDiffer() = runTest {
        val now = Clock.System.now().toEpochMilliseconds()
        val sent = mutableListOf<Position>()
        val tracker = tracker(fix(now - minutes(5)), sent)
        assertTrue(tracker.requestPosition("sos-mechanical", now - minutes(2)))
        assertTrue(tracker.requestPosition("sos-injury", now - minutes(1)))
        assertEquals(listOf(now - minutes(2), now - minutes(1)), sent.map { it.time })
        assertEquals(listOf<Long?>(now - minutes(5), now - minutes(5)), sent.map { it.fixTime })
        assertEquals(listOf<String?>("sos-mechanical", "sos-injury"), sent.map { it.alarm })
    }

    /** Only an alarm is touched: a position asked for without one keeps the fix's time, and an old one still goes. */
    @Test
    fun withoutAnAlarmNothingChanges() = runTest {
        val now = Clock.System.now().toEpochMilliseconds()
        val sent = mutableListOf<Position>()
        val tracker = tracker(fix(now - minutes(60)), sent)
        assertTrue(tracker.requestPosition())
        assertFalse(tracker.requestPosition("sos"), "an alarm is not sent from an hour old location")
        assertEquals(listOf(fix(now - minutes(60))), sent)
    }

    /** Raised, an alarm is kept with whose it is; raised again it stays as it stands. A new one takes its place. */
    @Test
    fun raising() = runTest {
        val store = StateStore(State()) {}
        val tracker = tracker(fix(0), mutableListOf(), store)
        tracker.raiseAlarm("sos-lost", 1000)
        assertEquals(RaisedAlarm("sos-lost", 1000, "test"), store.state.value.alarm)
        store.update { it.copy(alarm = it.alarm?.copy(sentAt = 5000)) }
        tracker.raiseAlarm("sos-lost", 1000)
        assertEquals(5000, store.state.value.alarm?.sentAt)
        tracker.raiseAlarm("sos-injury", 2000)
        assertEquals(RaisedAlarm("sos-injury", 2000, "test"), store.state.value.alarm)
    }

    /** Asked how an alarm stands: the answer comes once it is sent, or after the wait; none for one that another took the place of. */
    @Test
    fun askingAboutAnAlarm() = runTest {
        val store = StateStore(State()) {}
        val tracker = tracker(fix(0), mutableListOf(), store)
        assertNull(tracker.raisedAlarm(1000, 45), "never raised")
        tracker.raiseAlarm("sos-lost", 1000)
        val first = async { tracker.raisedAlarm(1000, 45) }
        runCurrent()
        assertFalse(first.isCompleted, "waits until it is sent")
        store.update { it.copy(alarm = it.alarm?.copy(sentAt = 5000)) }
        assertEquals(5000, first.await()?.sentAt)

        tracker.raiseAlarm("sos-injury", 2000)
        val late = async { tracker.raisedAlarm(2000, 45) }
        advanceTimeBy(45_001)
        runCurrent()
        assertTrue(late.isCompleted)
        assertTrue(late.await()!!.waiting)
        val replaced = async { tracker.raisedAlarm(2000, 45) }
        runCurrent()
        tracker.raiseAlarm("sos-other", 3000)
        assertNull(replaced.await())
        assertNull(tracker.raisedAlarm(2000, 45), "asking for an older one raises nothing")
        assertEquals("sos-other", store.state.value.alarm?.name)
    }
}
