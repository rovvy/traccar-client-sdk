package org.traccar.client

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A battery profile on an iPhone: full accuracy only while a fix is taken, and only good fixes are passed on. */
@OptIn(ExperimentalCoroutinesApi::class)
class SpacedFixesTest {

    private val updates = MutableSharedFlow<Position>(extraBufferCapacity = 8)
    private val emitted = mutableListOf<Position>()
    private val switches = mutableListOf<Pair<Long, Boolean>>() // when (seconds) the accuracy went full or low
    private var full = false
    private var clock = 0L // added to the test's time: a clock set back, or a timer that is late

    private fun TestScope.spaced() = SpacedFixes(
        updates,
        fullAccuracy = { if (it != full) switches += currentTime / 1000 to it; full = it },
        now = { currentTime + clock },
    )

    private fun TestScope.update(accuracy: Double, age: Long = 0) {
        updates.tryEmit(Position(latitude = 45.8, longitude = 24.15, accuracy = accuracy, time = currentTime + clock - age))
        runCurrent()
    }

    private fun TestScope.pass(seconds: Int) {
        advanceTimeBy(seconds * 1000L)
        runCurrent()
    }

    /** Every 120 s one window at full accuracy, which ends with the first fix within 20 m; low accuracy in between. */
    @Test
    fun oneGoodFixPerInterval() = runTest {
        backgroundScope.launch { spaced().run(120.seconds, 300.seconds, last = null, emit = emitted::add) }
        runCurrent()
        assertTrue(full, "the first one at once")
        pass(4)
        update(8.0)
        assertFalse(full)
        pass(120)
        assertTrue(full)
        pass(3)
        update(12.0)
        assertEquals(listOf(8.0, 12.0), emitted.map { it.accuracy })
        assertEquals(listOf(0L to true, 4L to false, 124L to true, 127L to false), switches)
    }

    /** Rough updates between two windows are never passed on, and neither is one from before the window. */
    @Test
    fun roughUpdatesStayOut() = runTest {
        backgroundScope.launch { spaced().run(120.seconds, 300.seconds, last = 0, emit = emitted::add) }
        pass(60)
        update(5.0)
        update(100.0)
        pass(60)
        assertTrue(full)
        update(10.0, age = 5_000)
        update(65.0)
        update(-1.0)
        assertTrue(full, "still waiting for a good one")
        assertEquals(emptyList(), emitted)
    }

    /** No fix within 20 m in 30 s: the best one so far goes when it is within 50 m. */
    @Test
    fun bestAfterTheWindow() = runTest {
        backgroundScope.launch { spaced().run(120.seconds, 300.seconds, last = null, emit = emitted::add) }
        runCurrent()
        listOf(48.0, 31.0, 44.0).forEach { update(it) }
        pass(30)
        assertEquals(listOf<Double?>(31.0), emitted.map { it.accuracy })
        assertFalse(full)
    }

    /** Nothing usable (a tunnel, a deep valley): nothing is passed on, and the next try comes after a minute. */
    @Test
    fun noFixTriesAgainAfterAMinute() = runTest {
        backgroundScope.launch { spaced().run(300.seconds, 300.seconds, last = null, emit = emitted::add) }
        runCurrent()
        update(80.0)
        pass(30)
        assertEquals(emptyList(), emitted)
        pass(60)
        assertEquals(listOf(0L to true, 30L to false, 90L to true), switches)
    }

    /** The first fix waits for the rest of the interval since [last]; a clock set back does not hold it for hours. */
    @Test
    fun startsFromTheLastFix() = runTest {
        pass(100)
        val job = backgroundScope.launch { spaced().run(120.seconds, 300.seconds, last = 40_000, emit = emitted::add) }
        pass(59)
        assertFalse(full)
        pass(1)
        assertTrue(full)
        job.cancelAndJoin()
        assertFalse(full, "a cancelled window leaves the low accuracy")
        clock = -7_200_000
        backgroundScope.launch { spaced().run(120.seconds, 300.seconds, last = 40_000, emit = emitted::add) }
        runCurrent()
        assertTrue(full)
    }

    /** The phone slept past the time and the timer is late: the next rough update starts the window. */
    @Test
    fun lateTimerIsCaughtByAnUpdate() = runTest {
        backgroundScope.launch { spaced().run(300.seconds, 300.seconds, last = 0, emit = emitted::add) }
        pass(60)
        clock = 280_000
        assertFalse(full)
        update(100.0)
        assertTrue(full)
    }

    /** No good fix for longer than the heartbeat: a sign of life goes out, without a place, and again after as long. */
    @Test
    fun signOfLifeWithoutAFix() = runTest {
        backgroundScope.launch { spaced().run(120.seconds, 300.seconds, last = 0, emit = emitted::add) }
        pass(299)
        assertEquals(emptyList(), emitted)
        pass(301)
        assertTrue(emitted.size in 1..2, "${emitted.size}")
        assertTrue(emitted.all { it.heartbeat && it.latitude == null })
    }

    /** An SOS takes the best fix of the window whatever its accuracy: a rough place helps more than none. */
    @Test
    fun bestFixWithoutALimit() = runTest {
        var got: Position? = null
        backgroundScope.launch { got = SpacedFixes.bestFix(updates, Double.MAX_VALUE) { currentTime } }
        runCurrent()
        listOf(400.0, 90.0, 120.0).forEach { update(it) }
        pass(30)
        assertEquals(90.0, got?.accuracy)
    }
}
