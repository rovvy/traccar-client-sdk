package org.traccar.client

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlin.time.Clock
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
 * Fixes from one location manager, which runs from the start of tracking to its stop: iOS suspends an app with no
 * location updates, and a suspended app gives no heartbeat and does not notice that the phone moves again. Only its
 * accuracy changes, so nothing is started anew in the background, which iOS may refuse.
 * - Moving: the config's accuracy, every fix passed on.
 * - Moving in a battery profile ([IosBatteryProfiles]): one fix at that accuracy per interval of the profile
 *   ([SpacedFixes]), the low accuracy ([LOW_ACCURACY]) in between.
 * - At rest (stop detection): the low accuracy, no fix passed on.
 *
 * While location is not allowed the manager stays, so tracking goes on by itself once it is. Everything runs on the
 * main thread.
 */
class IosLocationSource(
    scope: ComponentCoroutineScope,
    config: Config,
    state: StateFlow<State>,
    profiles: IosBatteryProfiles,
) : LocationSource {

    /** [profileSeconds]: the interval of the battery profile in use, while moving; null: none. */
    private data class Mode(val location: LocationMode, val profileSeconds: Int? = null)

    private val locationConfig = config.location.effective
    // a profile never takes fixes more often than the filter keeps them
    private val shortestSeconds = config.location.intervalSeconds
    private val mainScope = scope + Dispatchers.Main

    override val positions = MutableSharedFlow<Position>(extraBufferCapacity = 8)

    /** Every update of the manager, whatever its accuracy; [positions] has the ones passed on. */
    private val updates = MutableSharedFlow<Position>(extraBufferCapacity = 8)
    private val spaced = SpacedFixes(updates, ::setFullAccuracy)

    private var manager: CLLocationManager? = null
    private var updating = false
    private var fullAccuracy = false
    private var passOn = false // moving without a profile: every update is a position
    private var passOnSince = 0L // updates from before are rough ones
    private var lastPassedOn: Long? = null // when a position last went out (epoch milliseconds); null: none since the rest
    private var refusalLogged = false
    private val waiting = mutableListOf<CompletableDeferred<CLLocation?>>()
    // location managers hold their delegate weakly: the ones in use are kept here
    private var managerDelegate: NSObject? = null
    private val requestDelegates = mutableSetOf<NSObject>()

    init {
        val modes = combine(state, profiles.active) { current, profile ->
            val location = current.locationMode()
            Mode(location, profile?.intervalSeconds?.takeIf { location == LocationMode.Active })
        }
        mainScope.observeLatest(modes, inactive = Mode(LocationMode.Off)) { mode ->
            when (mode.location) {
                LocationMode.Active -> if (mode.profileSeconds == null) move() else moveSpaced(mode.profileSeconds)
                LocationMode.Stationary -> rest()
                LocationMode.Off -> stop()
            }
        }
    }

    private fun move() {
        if (manager != null && !passOn) passOnSince = nowMs()
        passOn = true
        run(full = true)
        Log.log("Location updates at full accuracy")
    }

    private suspend fun moveSpaced(profileSeconds: Int) {
        endPassOn()
        val seconds = maxOf(profileSeconds, shortestSeconds)
        run(full = false)
        Log.log("Location updates at low accuracy, a full one every $seconds s")
        spaced.run(seconds.seconds, lastPassedOn, ::pass)
    }

    private suspend fun rest() {
        if (updating) { // the rest spot
            if (passOn) awaitUpdate(FINAL_FIX_TIMEOUT) else spaced.take()?.let(::pass)
        }
        endPassOn()
        lastPassedOn = null
        run(full = false)
        Log.log("Location updates at rest")
    }

    /** The updates are rough from here on: whoever waits for one gets none, and asks for a fix of its own ([fetchOnce]). */
    private fun endPassOn() {
        passOn = false
        waiting.toList().forEach { it.complete(null) }
    }

    private fun pass(position: Position) {
        lastPassedOn = nowMs()
        positions.tryEmit(position)
    }

    /** The manager, opened when there is none, at the full or the low accuracy. */
    private fun run(full: Boolean) {
        setFullAccuracy(full)
        if (manager == null) open()
    }

    private fun setFullAccuracy(full: Boolean) {
        fullAccuracy = full
        manager?.desiredAccuracy = currentAccuracy()
    }

    private fun currentAccuracy() = if (fullAccuracy) locationConfig.accuracy.toIosAccuracy() else LOW_ACCURACY

    private fun stop() {
        val current = manager ?: return
        current.stopUpdatingLocation()
        current.stopMonitoringSignificantLocationChanges()
        current.delegate = null
        managerDelegate = null
        manager = null
        updating = false
        fullAccuracy = false
        passOn = false
        lastPassedOn = null
        refusalLogged = false
        Log.log("Location updates stopped")
    }

    private fun open() {
        val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
            override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
                val locations = didUpdateLocations.filterIsInstance<CLLocation>()
                for (location in locations) {
                    val position = location.toPosition()
                    updates.tryEmit(position)
                    if (passOn && position.time >= passOnSince) {
                        pass(position)
                        waiting.toList().forEach { it.complete(location) }
                    }
                }
            }

            override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
                waiting.toList().forEach { it.complete(null) }
            }

            override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) = followPermission(manager)
        }
        managerDelegate = delegate
        val opened = CLLocationManager().apply {
            this.delegate = delegate
            desiredAccuracy = currentAccuracy()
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
        // in a profile or at rest the updates are rough
        val next = if (updating && passOn) awaitUpdate(LOCATION_FETCH_TIMEOUT) else null
        val location = next ?: if (updating && passOn) manager?.location else requestOne()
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
        val LOW_ACCURACY = kCLLocationAccuracyHundredMeters
    }
}

private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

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
