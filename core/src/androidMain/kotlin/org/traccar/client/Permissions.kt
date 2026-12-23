package org.traccar.client

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.getSystemService
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.CompletableDeferred

fun hasPermission(context: Context, permission: String): Boolean =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/** The phone's own Location switch: with it off no app gets a position, whatever it is allowed. */
internal fun isLocationOff(context: Context): Boolean =
    context.getSystemService<LocationManager>()?.let { !LocationManagerCompat.isLocationEnabled(it) } == true

/**
 * What tracking asks for in the foreground. Precise location is asked together with approximate location: Android 12
 * and up ignores or narrows a request for precise location alone. A rider who picks "Approximate" has no precise
 * location, which tracking needs, so the request counts as refused (PermissionActivity).
 */
internal fun foregroundPermissions(): List<String> = buildList {
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        add(Manifest.permission.ACTIVITY_RECOGNITION)
    }
}

/**
 * Whether a one-off position (an SOS) can be taken: any location permission is enough, approximate too (a position a
 * few km off is better than none in an emergency). Location all the time, notifications and physical activity are
 * what tracking asks for, not what one position needs.
 */
internal fun canRequestPosition(granted: (String) -> Boolean): Boolean =
    granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)

suspend fun ensurePermissions(context: Context): Boolean {
    val granted = foregroundPermissions().all { hasPermission(context, it) } &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            hasPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))
    if (granted) return true

    val deferred = CompletableDeferred<Boolean>()
    PermissionActivity.pending = deferred
    context.startActivity(
        Intent(context, PermissionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    return deferred.await()
}
