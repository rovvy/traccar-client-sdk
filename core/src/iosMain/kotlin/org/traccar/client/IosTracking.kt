package org.traccar.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.CoreLocation.CLAccuracyAuthorization
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.darwin.NSObject

/**
 * Starts tracking once precise location is allowed, as Android's startTracking does: asks when it was never asked, and
 * answers false, with tracking off, when it is refused. With [testPositions] it is a test ([Tracker.startTest]). For
 * Swift, which cannot catch a Kotlin exception other than a cancellation.
 *
 * "While using the app" is enough to start. "Always", with which iOS starts an app again that it ended, is the app's to
 * ask for afterwards: asked first, iOS offers only "While using", and puts the question about "Always" at a time of its
 * own choosing.
 */
suspend fun startTracking(tracker: Tracker, testPositions: Int?): Boolean {
    if (!askLocation()) {
        Log.log("Location permission denied")
        return false
    }
    if (testPositions == null) tracker.start() else tracker.startTest(testPositions)
    return true
}

private suspend fun askLocation(): Boolean = withContext(Dispatchers.Main) {
    val answer = CompletableDeferred<Boolean>()
    val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
        // also called once with the present status, which may say "not asked yet"
        override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) {
            manager.allowsPreciseLocation()?.let { answer.complete(it) }
        }
    }
    val manager = CLLocationManager()
    manager.allowsPreciseLocation()?.let { return@withContext it }
    manager.delegate = delegate
    manager.requestWhenInUseAuthorization()
    val allowed = answer.await()
    // the manager holds its delegate weakly: used after the wait, so it is kept through it
    if (manager.delegate === delegate) manager.delegate = null
    allowed
}

/** Null: not asked yet. */
private fun CLLocationManager.allowsPreciseLocation(): Boolean? = authorizationStatus.allowsLocation()
    ?.let { it && accuracyAuthorization == CLAccuracyAuthorization.CLAccuracyAuthorizationFullAccuracy }
