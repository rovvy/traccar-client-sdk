package org.traccar.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.darwin.NSObject

/**
 * Starts tracking once location is allowed, as Android's startTracking does: asks when it was never asked, and answers
 * false, with tracking off, when it is refused. "While using the app" is enough to start. For Swift, which cannot catch
 * a Kotlin exception other than a cancellation.
 */
suspend fun startTracking(tracker: Tracker): Boolean {
    if (!askLocation()) {
        Log.log("Location permission denied")
        return false
    }
    tracker.start()
    return true
}

private suspend fun askLocation(): Boolean = withContext(Dispatchers.Main) {
    val answer = CompletableDeferred<Boolean>()
    val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
        // also called once with the present status, which may say "not asked yet"
        override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) {
            manager.authorizationStatus.allowsLocation()?.let { answer.complete(it) }
        }
    }
    val manager = CLLocationManager()
    manager.authorizationStatus.allowsLocation()?.let { return@withContext it }
    manager.delegate = delegate
    manager.requestAlwaysAuthorization()
    val allowed = answer.await()
    // the manager holds its delegate weakly: used after the wait, so it is kept through it
    if (manager.delegate === delegate) manager.delegate = null
    allowed
}
