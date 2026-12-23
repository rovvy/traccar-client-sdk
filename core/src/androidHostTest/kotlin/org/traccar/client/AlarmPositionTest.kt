package org.traccar.client

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.flow.emptyFlow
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

/** The time and place an alarm (an SOS) goes out with when the phone has no fresh fix. */
class AlarmPositionTest {

    private val drivers = mutableListOf<JdbcSqliteDriver>()

    @AfterTest
    fun close() = drivers.forEach { it.close() }

    private fun minutes(n: Int) = n.minutes.inWholeMilliseconds
    private fun fix(time: Long) = Position(latitude = 45.8, longitude = 24.15, accuracy = 5.0, time = time)

    /** The phone's last known location goes with the time the alarm was raised, the place kept. */
    @Test
    fun aCachedFixCarriesTheAlarmsTime() {
        val sent = alarmPosition(fix(minutes(100)), raised = minutes(105), now = minutes(106))
        assertEquals(fix(minutes(105)), sent)
    }

    /** A fix taken after the alarm was raised keeps its own time: that is when the phone was there. */
    @Test
    fun aFreshFixKeepsItsTime() {
        assertEquals(fix(minutes(106)), alarmPosition(fix(minutes(106)), raised = minutes(105), now = minutes(106)))
    }

    /** A location from over 15 minutes ago is not sent as the place of an alarm; exactly 15 still is. */
    @Test
    fun anOldFixIsNotSent() {
        assertNull(alarmPosition(fix(minutes(100)), raised = minutes(116), now = minutes(116)))
        assertEquals(minutes(115), alarmPosition(fix(minutes(100)), raised = minutes(115), now = minutes(115))?.time)
    }

    private suspend fun tracker(cached: Position, sent: MutableList<Position>): Tracker {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { drivers += it }
        Database.Schema.create(driver)
        return Tracker(
            config = Config(serverUrl = "https://example.org", deviceId = "test"),
            stateStore = StateStore.create(driver),
            locationSource = object : LocationSource {
                override val positions = emptyFlow<Position>()
                override suspend fun fetchOnce() = cached
            },
            batteryProcessor = { it },
            uploader = object : Uploader {
                override suspend fun upload(position: Position): Boolean = sent.add(position)
            },
            queue = DatabaseQueue(driver),
            componentScope = ComponentCoroutineScope(),
        )
    }

    /** Two alarms with the same last known location go out with two times, so a server takes both. */
    @Test
    fun twoAlarmsWithOneCachedFixDiffer() = runTest {
        val now = Clock.System.now().toEpochMilliseconds()
        val sent = mutableListOf<Position>()
        val tracker = tracker(fix(now - minutes(5)), sent)
        assertTrue(tracker.requestPosition("sos-mechanical", now - minutes(2)))
        assertTrue(tracker.requestPosition("sos-injury", now - minutes(1)))
        assertEquals(listOf(now - minutes(2), now - minutes(1)), sent.map { it.time })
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
        assertEquals(listOf(now - minutes(60)), sent.map { it.time })
    }
}
