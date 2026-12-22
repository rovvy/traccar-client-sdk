package org.traccar.client

import android.Manifest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** When Android lets the tracking service run and when the rider is told it does not, by the location permission and whether the app is on the screen. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServiceStartTest {

    private val whileUsing = setOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    private val always = whileUsing + Manifest.permission.ACCESS_BACKGROUND_LOCATION

    private fun canRun(granted: Set<String>, visible: Boolean, sdkInt: Int = 34) = canRunService(sdkInt, visible) { it in granted }

    /** Location all the time: with the app open and in the background. */
    @Test
    fun allTheTime() {
        assertTrue(canRun(always, visible = true))
        assertTrue(canRun(always, visible = false))
    }

    /** Location while using the app: only with the app open; in the background too before Android 10, which has one permission. */
    @Test
    fun whileUsingTheApp() {
        assertTrue(canRun(whileUsing, visible = true))
        assertFalse(canRun(whileUsing, visible = false))
        assertTrue(canRun(whileUsing, visible = false, sdkInt = 28))
    }

    /** No location: never. */
    @Test
    fun noLocation() {
        assertFalse(canRun(emptySet(), visible = true))
        assertFalse(canRun(emptySet(), visible = false, sdkInt = 28))
    }

    /** The "tracking has stopped" notice: at the first refusal, then again only after 3 hours, or when the clock went back. */
    @Test
    fun noticeOnceIn3Hours() {
        val shown = 1_000_000_000L
        val threeHours = 3 * 3_600_000L
        assertTrue(noticeDue(0, shown))
        assertFalse(noticeDue(shown, shown + 300_000))
        assertFalse(noticeDue(shown, shown + threeHours - 1))
        assertTrue(noticeDue(shown, shown + threeHours))
        assertTrue(noticeDue(shown, shown - 1))
    }

    /** Location refused at the start, then allowed and the service running again: the updates are asked for again, and work. */
    @Test
    fun updatesAskedAgainOnceTheServiceRuns() = runTest(UnconfinedTestDispatcher()) {
        var allowed = false
        var running = false
        backgroundScope.launch {
            keepLocationUpdates(
                start = { if (allowed) running = true else throw SecurityException("location") },
                stop = { running = false },
            )
        }
        assertFalse(running)
        allowed = true
        ServiceRefusal.over.emit(Unit)
        assertTrue(running)
    }
}
