package org.traccar.client

import android.Manifest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What tracking asks the rider for. */
class PermissionsTest {

    /**
     * The foreground request: precise location always comes with approximate location, as Android 12 and up needs.
     * Expects both in the list, approximate first.
     */
    @Test
    fun preciseWithApproximate() {
        val p = foregroundPermissions()
        val coarse = p.indexOf(Manifest.permission.ACCESS_COARSE_LOCATION)
        val fine = p.indexOf(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(coarse >= 0 && fine > coarse, "both asked, approximate first: $p")
    }

    /**
     * An SOS needs precise location only: without location all the time, notifications or physical activity it is
     * still taken, without precise location it is refused. Expects true with only precise location, false without it.
     */
    @Test
    fun sosNeedsPreciseLocationOnly() {
        assertTrue(canRequestPosition { it == Manifest.permission.ACCESS_FINE_LOCATION })
        assertFalse(canRequestPosition { it != Manifest.permission.ACCESS_FINE_LOCATION })
    }

    /**
     * The tracking service runs in the foreground on every Android from 8 on, whatever the notification permission,
     * so Android keeps it with the screen off. Expects foreground on Android 8, 13 and 15, not on 7.
     */
    @Test
    fun serviceAlwaysInForeground() {
        assertFalse(startsInForeground(25))
        assertTrue(startsInForeground(26))
        assertTrue(startsInForeground(33))
        assertTrue(startsInForeground(35))
    }
}
