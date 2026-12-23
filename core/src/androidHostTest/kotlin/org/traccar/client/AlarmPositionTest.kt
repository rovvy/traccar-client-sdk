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

    /** Raising answers once the alarm was sent, or after the wait; the same time again only asks; a newer alarm ends the question. */
    @Test
    fun raisingAnswers() = runTest {
        val store = StateStore(State()) {}
        val tracker = tracker(fix(0), mutableListOf(), store)
        val first = async { tracker.raiseAlarm("sos-lost", 1000, 45) }
        runCurrent()
        assertEquals("sos-lost", store.state.value.alarm?.name)
        assertFalse(first.isCompleted, "waits until it is sent")
        store.update { it.copy(alarm = it.alarm?.copy(sentAt = 5000)) }
        assertEquals(5000, first.await()?.sentAt)
        assertEquals(5000, tracker.raiseAlarm("sos-lost", 1000, 45)?.sentAt, "asked again: nothing new raised")

        val late = async { tracker.raiseAlarm("sos-injury", 2000, 45) }
        runCurrent()
        advanceTimeBy(45_001)
        runCurrent()
        assertTrue(late.isCompleted)
        assertTrue(late.await()!!.waiting)
        val replaced = async { tracker.raiseAlarm("sos-injury", 2000, 45) }
        runCurrent()
        val newer = async { tracker.raiseAlarm("sos-other", 3000, 45) }
        runCurrent()
        assertNull(replaced.await())
        assertEquals("sos-other", newer.await()?.name)
    }
}
