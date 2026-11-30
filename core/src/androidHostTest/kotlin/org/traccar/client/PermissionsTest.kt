package org.traccar.client

import android.Manifest
import kotlin.test.Test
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
}
