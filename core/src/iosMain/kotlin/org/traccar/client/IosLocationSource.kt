package org.traccar.client

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreLocation.CLAccuracyAuthorization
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
 * - At rest (stop detection), and with tracking off while an alarm is sent or its place looked for: the low accuracy,
 *   no fix passed on.
 *
 * While location is not allowed the manager stays, so tracking goes on by itself once it is. Everything runs on the
 * main thread.
 */
class IosLocationSource(
    scope: ComponentCoroutineScope,
    config: Config,
    private val state: StateFlow<State>,
    profiles: IosBatteryProfiles,
) : LocationSource {

    /** [profile]: the battery profile in use, while moving; null: none. */
    private data class Mode(val location: LocationMode, val profile: BatteryProfile? = null)

    private val locationConfig = config.location.effective
    private val givenLocation = config.location // what a profile's times are laid over ([BatteryProfile.over])
    private val mainScope = scope + Dispatchers.Main

    override val positions = MutableSharedFlow<Position>(extraBufferCapacity = 8)

    /** Every update of the manager, whatever its accuracy; [positions] has the ones passed on. */
    internal val updates = MutableSharedFlow<Position>(extraBufferCapacity = 8)
    private val spaced = SpacedFixes(updates, ::setFullAccuracy)

    private var manager: CLLocationManager? = null
    private var updating = false
    // moving without a profile, so every update is a position: since when, after a time at the low accuracy (epoch
    // milliseconds; 0: from the start); null: the updates are not passed on
    private var passOnSince: Long? = null
    private val passOn get() = passOnSince != null
    private var passedOn = false // a position went out since the start or the rest
    private var refusalLogged = false
    private var switchLook: Job? = null
    private val waiting = mutableListOf<CompletableDeferred<CLLocation?>>()
    // location managers hold their delegate weakly: the ones in use are kept here
    private var managerDelegate: NSObject? = null
    private val requestDelegates = mutableSetOf<NSObject>()

    init {
        val modes = combine(state, profiles.active) { current, profile ->
            val location = current.awakeMode()
            Mode(location, profile?.takeIf { location == LocationMode.Active })
        }
        mainScope.observeLatest(modes, inactive = Mode(LocationMode.Off)) { mode ->
            when (mode.location) {
                LocationMode.Active -> if (mode.profile == null) move() else moveSpaced(mode.profile)
                LocationMode.Stationary -> rest()
                LocationMode.Off -> stop()
            }
        }
    }

    private fun move() {
        val current = manager
        passOnSince = if (current == null) 0 else passOnSince ?: nowMs()
        run(full = true)
        if (updating) current?.startUpdatingLocation()
        Log.log("Location updates at full accuracy")
    }

    private suspend fun moveSpaced(profile: BatteryProfile) {
        endPassOn()
        val times = profile.over(givenLocation)
        run(full = false)
        Log.log("Location updates at low accuracy, a full one every ${times.intervalSeconds} s")
        // from the last position kept, not the last fix: without a profile most fixes are dropped
        val last = state.value.lastAcceptedLocation?.time.takeIf { passedOn }
        spaced.run(times.intervalSeconds.seconds, times.heartbeatIntervalSeconds.seconds, last, ::pass)
    }

    private suspend fun rest() {
        if (updating) { // the rest spot
            if (passOn) awaitUpdate(FINAL_FIX_TIMEOUT) else spaced.take()?.let(::pass)
        }
        endPassOn()
        passedOn = false
        run(full = false)
        Log.log("Location updates at rest")
    }

    /** The updates are rough from here on: whoever waits for one gets none, and asks for a fix of its own ([fetchOnce]). */
    private fun endPassOn() {
        passOnSince = null
        waiting.toList().forEach { it.complete(null) }
    }

    private fun pass(position: Position) {
        passedOn = true
        positions.tryEmit(position)
    }

    /** The manager, opened when there is none, at the full or the low accuracy. */
    private fun run(full: Boolean) {
        if (manager == null) open(full) else setFullAccuracy(full)
    }

    private fun setFullAccuracy(full: Boolean) {
        manager?.desiredAccuracy = accuracyFor(full)
    }

    private fun accuracyFor(full: Boolean): Double {
        if (!full) return LOW_ACCURACY
        val given = locationConfig.accuracy.toIosAccuracy()
        return if (passOn) given else minOf(given, kCLLocationAccuracyBest) // one fix of a profile is a GPS one
    }

    /** Not the rough ones that still come just after the low accuracy; with nothing better they count after a while. */
    private fun passesOn(position: Position): Boolean {
        val passed = position.time - (passOnSince ?: return false)
        return passed > SpacedFixes.WINDOW.inWholeMilliseconds || (passed >= 0 && position.isWithin(SpacedFixes.USABLE_METERS))
    }

    private fun stop() {
        val current = manager ?: return
        current.stopUpdatingLocation()
        current.stopMonitoringSignificantLocationChanges()
        current.delegate = null
        managerDelegate = null
        manager = null
        updating = false
        endPassOn()
        passedOn = false
        refusalLogged = false
        switchLook?.cancel()
        updateStatus { it.copy(locationOff = false) }
        Log.log("Location updates stopped")
    }

    private fun open(full: Boolean) {
        val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
            override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
                val locations = didUpdateLocations.filterIsInstance<CLLocation>()
                var newest: CLLocation? = null
                for (location in locations) {
                    val position = location.toPosition()
                    updates.tryEmit(position)
                    if (passesOn(position)) {
                        pass(position)
                        newest = location
                    }
                }
                newest?.let { passed -> waiting.toList().forEach { it.complete(passed) } }
            }

            override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
                waiting.toList().forEach { it.complete(null) }
            }

            override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) = followPermission(manager)
        }
        managerDelegate = delegate
        val opened = CLLocationManager().apply {
            this.delegate = delegate
            desiredAccuracy = accuracyFor(full)
            distanceFilter = kCLDistanceFilterNone
            allowsBackgroundLocationUpdates = true
            pausesLocationUpdatesAutomatically = false
        }
        manager = opened
        // not for an alarm alone: it goes without a place too, and a question would stand in its way
        if (state.value.enabled && opened.authorizationStatus == kCLAuthorizationStatusNotDetermined) opened.requestWhenInUseAuthorization()
        followPermission(opened)
    }

    /** Starts the updates once location is allowed, also when that comes later; a refusal is logged once. */
    private fun followPermission(current: CLLocationManager) {
        if (current != manager) return
        val allowed = current.authorizationStatus.allowsLocation()
        noteLocationSwitch(allowed == true)
        when (allowed) {
            true -> {
                if (!current.isPrecise()) Log.log("Precise location off: places are rough")
                refusalLogged = false
                // asked for at each change: only with "Always" does iOS start an app again that it ended
                current.startMonitoringSignificantLocationChanges()
                if (updating) return
                updating = true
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

    /** The phone's own Location switch: off, no app is allowed. iOS answers that question slowly: not on the main thread. */
    private fun noteLocationSwitch(allowed: Boolean) {
        switchLook?.cancel()
        switchLook = mainScope.launch {
            val off = !allowed && !withContext(Dispatchers.Default) { CLLocationManager.locationServicesEnabled() }
            if (off) Log.log("Location off")
            updateStatus { it.copy(locationOff = off) }
        }
    }

    // a request for one fix may not run on a manager that is updating (Apple, requestLocation): there the next update is it
    override suspend fun fetchOnce(): Position? = withContext(Dispatchers.Main) {
        val next = if (updating && passOn) awaitUpdate(LOCATION_FETCH_TIMEOUT) else null
        when {
            next != null -> next.toPosition()
            updating && passOn -> manager?.location?.toPosition()
            // in a battery profile: the updates are rough, and GPS starts cold, so not the first fix but the best.
            // Not updating (location refused): below, where the first error ends the wait
            updating && state.value.locationMode() == LocationMode.Active -> withOwnManager { own, fixes ->
                own.startUpdatingLocation()
                SpacedFixes.bestFix(fixes.filterNotNull().map { it.toPosition() }, usableMeters = Double.MAX_VALUE)
                    ?: own.location?.toPosition()
            }
            else -> withOwnManager { own, fixes ->
                own.requestLocation()
                (withTimeoutOrNull(LOCATION_FETCH_TIMEOUT) { fixes.first() } ?: own.location)?.toPosition()
            }
        }
    }

    override suspend fun lastKnown(): Position? = withContext(Dispatchers.Main) {
        (manager ?: CLLocationManager()).location?.toPosition()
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

    /** [block] with a location manager of its own at full accuracy and what that one gives (null: an error). */
    private suspend fun <T> withOwnManager(block: suspend (CLLocationManager, Flow<CLLocation?>) -> T): T {
        val fixes = MutableSharedFlow<CLLocation?>(extraBufferCapacity = 8)
        val delegate = object : NSObject(), CLLocationManagerDelegateProtocol {
            override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
                fixes.tryEmit(didUpdateLocations.lastOrNull() as? CLLocation)
            }

            override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
                fixes.tryEmit(null)
            }
        }
        requestDelegates += delegate
        val own = CLLocationManager().apply {
            this.delegate = delegate
            desiredAccuracy = locationConfig.accuracy.toIosAccuracy()
            allowsBackgroundLocationUpdates = true
        }
        return try {
            block(own, fixes)
        } finally {
            own.stopUpdatingLocation() // ends a request still running
            own.delegate = null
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

/** Precise location is on for the app; off, iOS gives places kilometers off. */
internal fun CLLocationManager.isPrecise(): Boolean = accuracyAuthorization == CLAccuracyAuthorization.CLAccuracyAuthorizationFullAccuracy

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
