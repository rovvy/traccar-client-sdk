package org.traccar.client

import android.Manifest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When Android lets the tracking service run, by the location permission and whether the app is on the screen. */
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
}
