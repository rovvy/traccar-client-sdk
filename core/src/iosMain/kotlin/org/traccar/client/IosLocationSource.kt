package org.traccar.client

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreLocation.CLAuthorizationStatus
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedWhenInUse
import platform.CoreLocation.kCLAuthorizationStatusNotDetermined
import platform.CoreLocation.kCLDistanceFilterNone
import platform.CoreLocation.kCLLocationAccuracyBest
import platform.CoreLocation.kCLLocationAccuracyBestForNavigation
import platform.CoreLocation.kCLLocationAccuracyHundredMeters
import platform.CoreLocation.kCLLocationAccuracyKilometer
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.timeIntervalSince1970
import platform.darwin.NSObject

/**
 * Fixes from one location manager. Moving: at the config's accuracy. At rest (stop detection) the manager keeps running
 * at a low accuracy ([REST_ACCURACY]) and its fixes are not used: iOS suspends an app with no location updates, and a
 * suspended app gives no heartbeat and does not notice that the phone moves again. Off: stopped.
 *
 * While location is not allowed the manager stays, so tracking goes on by itself once it is. Everything runs on the
 * main thread.
 */
class IosLocationSource(
    scope: ComponentCoroutineScope,
    config: Config,
    state: StateFlow<State>,
) : LocationSource {

    private val locationConfig = config.location.effective
    private val mainScope = scope + Dispatchers.Main

    override val positions = MutableSharedFlow<Position>(extraBufferCapacity = 8)

    private var manager: CLLocationManager? = null
    private var updating = false
    private var resting = false
    private var refusalLogged = false
    private var movingSince: NSDate? = null // left rest then: fixes from before are the coarse ones of the rest
    private val waiting = mutableListOf<CompletableDeferred<CLLocation?>>()
    // location managers hold their delegate weakly: the ones in use are kept here
    private var managerDelegate: NSObject? = null
    private val requestDelegates = mutableSetOf<NSObject>()

    init {
        mainScope.observeState(state, State::locationMode, inactive = LocationMode.Off) { mode ->
            when (mode) {
                LocationMode.Active -> move()
                LocationMode.Stationary -> rest()
                LocationMode.Off -> stop()
            }
        }
    }

    private fun move() {
        val current = manager
        if (current == null) {
            open(atRest = false)
        } else if (resting) {
            resting = false
            movingSince = NSDate()
            current.desiredAccuracy = locationConfig.accuracy.toIosAccuracy()
            if (updating) current.startUpdatingLocation()
            Log.log("Location updates at full accuracy")
        }
    }

    private suspend fun rest() {
        val current = manager
        if (current == null) {
            open(atRest = true)
        } else if (!resting) {
            if (updating) awaitUpdate(FINAL_FIX_TIMEOUT) // the rest spot
            resting = true
            current.desiredAccuracy = REST_ACCURACY
            Log.log("Location updates at rest")
        }
    }

    private fun stop() {
        val current = manager ?: return
        current.stopUpdatingLocation()
        current.stopMonitoringSignificantLocationChanges()
        current.delegate = null
        managerDelegate = null
        manager = null
        updating = false
        resting = false
        refusalLogged = false
        Log.log("Location updates stopped")
    }

    private fun open(atRest: Boolean) {
        val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
            override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
                val since = movingSince
                val locations = didUpdateLocations.filterIsInstance<CLLocation>()
                    .filter { since == null || it.timestamp.timeIntervalSince1970 >= since.timeIntervalSince1970 }
                if (!resting) locations.forEach { positions.tryEmit(it.toPosition()) }
                locations.lastOrNull()?.let { newest -> waiting.toList().forEach { it.complete(newest) } }
            }

            override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
                waiting.toList().forEach { it.complete(null) }
            }

            override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) = followPermission(manager)
        }
        managerDelegate = delegate
        resting = atRest
        val opened = CLLocationManager().apply {
            this.delegate = delegate
            desiredAccuracy = if (atRest) REST_ACCURACY else locationConfig.accuracy.toIosAccuracy()
            distanceFilter = kCLDistanceFilterNone
            allowsBackgroundLocationUpdates = true
            pausesLocationUpdatesAutomatically = false
        }
        manager = opened
        if (opened.authorizationStatus == kCLAuthorizationStatusNotDetermined) opened.requestAlwaysAuthorization()
        followPermission(opened)
    }

    /** Starts the updates once location is allowed, also when that comes later; a refusal is logged once. */
    private fun followPermission(current: CLLocationManager) {
        if (current != manager) return
        when (current.authorizationStatus.allowsLocation()) {
            true -> {
                refusalLogged = false
                if (updating) return
                updating = true
                current.startMonitoringSignificantLocationChanges()
                current.startUpdatingLocation()
                Log.log("Location updates started")
            }
            false -> {
                updating = false
                if (!refusalLogged) Log.log("Location permission denied")
                refusalLogged = true
            }
            null -> updating = false // "Allow once" ran out
        }
    }

    // a request for one fix may not run on a manager that is updating (Apple, requestLocation): there the next update is it
    override suspend fun fetchOnce(): Position? = withContext(Dispatchers.Main) {
        val active = manager?.takeIf { updating && !resting }
        val location = if (active != null) awaitUpdate(LOCATION_FETCH_TIMEOUT) ?: active.location else requestOne()
        location?.toPosition()
    }

    private suspend fun awaitUpdate(timeout: Duration): CLLocation? {
        val next = CompletableDeferred<CLLocation?>()
        waiting += next
        return try {
            withTimeoutOrNull(timeout) { next.await() }
        } finally {
            waiting -= next
        }
    }

    private suspend fun requestOne(): CLLocation? {
        val answer = CompletableDeferred<CLLocation?>()
        val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
            override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
                answer.complete(didUpdateLocations.lastOrNull() as? CLLocation)
            }

            override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
                answer.complete(null)
            }
        }
        requestDelegates += delegate
        val single = CLLocationManager().apply {
            this.delegate = delegate
            desiredAccuracy = locationConfig.accuracy.toIosAccuracy()
            allowsBackgroundLocationUpdates = true
        }
        return try {
            single.requestLocation()
            withTimeoutOrNull(LOCATION_FETCH_TIMEOUT) { answer.await() } ?: single.location
        } finally {
            single.stopUpdatingLocation() // ends a request still running
            single.delegate = null
            requestDelegates -= delegate
        }
    }

    private companion object {
        val FINAL_FIX_TIMEOUT = 10.seconds

        /**
         * The lowest accuracy that keeps the app running: since iOS 16.4 an app that also monitors significant changes
         * is suspended in the background when it asks for less than a hundred metres, or sets a distance filter.
         */
        val REST_ACCURACY = kCLLocationAccuracyHundredMeters
    }
}

/** true: allowed (always or while using), false: refused, null: not asked yet. */
internal fun CLAuthorizationStatus.allowsLocation(): Boolean? = when (this) {
    kCLAuthorizationStatusAuthorizedAlways, kCLAuthorizationStatusAuthorizedWhenInUse -> true
    kCLAuthorizationStatusNotDetermined -> null
    else -> false
}

private fun Accuracy.toIosAccuracy(): Double = when (this) {
    Accuracy.HIGHEST -> kCLLocationAccuracyBestForNavigation
    Accuracy.HIGH -> kCLLocationAccuracyBest
    Accuracy.MEDIUM -> kCLLocationAccuracyHundredMeters
    Accuracy.LOW -> kCLLocationAccuracyKilometer
}

@OptIn(ExperimentalForeignApi::class)
private fun CLLocation.toPosition(): Position {
    val (latitude, longitude) = coordinate.useContents { latitude to longitude }
    val timestamp: NSDate = timestamp
    return Position(
        latitude = latitude,
        longitude = longitude,
        accuracy = horizontalAccuracy,
        time = (timestamp.timeIntervalSince1970 * 1000).toLong(),
        altitude = if (verticalAccuracy >= 0) altitude else null,
        speed = if (speed >= 0) speed else null,
        bearing = if (course >= 0) course else null,
    )
}
