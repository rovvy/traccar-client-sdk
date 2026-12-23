package org.traccar.client

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.os.Looper
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine

@SuppressLint("MissingPermission")
class FusedLocationSource(
    scope: ComponentCoroutineScope,
    context: Context,
    config: Config,
    state: StateFlow<State>,
) : LocationSource {

    private val locationConfig = config.location.effective

    private val appContext = context.applicationContext
    private val client: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(appContext)

    override val positions = MutableSharedFlow<Position>(extraBufferCapacity = 8)

    private var callback: LocationCallback? = null

    init {
        scope.observeState(state, State::locationMode, inactive = LocationMode.Off) { mode ->
            when (mode) {
                LocationMode.Active -> keepLocationUpdates(::ensureStarted, ::stopUpdates)
                LocationMode.Stationary -> whenLocationAllowed { ensureStopped(awaitFinalFix = true) }
                LocationMode.Off -> whenLocationAllowed { ensureStopped(awaitFinalFix = false) }
            }
        }
    }

    private fun ensureStarted() {
        if (callback != null) return
        startUpdates(locationConfig)
    }

    private suspend fun ensureStopped(awaitFinalFix: Boolean) {
        if (callback == null) return
        if (awaitFinalFix) {
            val finalFix = awaitCurrentLocation()
            finalFix?.let { positions.emit(it.toPosition()) }
        }
        stopUpdates()
    }

    override suspend fun fetchOnce(): Position? = try {
        (awaitCurrentLocation() ?: awaitLastLocation())?.toPosition()
    } catch (e: SecurityException) {
        Log.log("Location permission missing: $e")
        null
    }

    override suspend fun lastKnown(): Position? = awaitLastLocation()?.toPosition()

    private fun startUpdates(locationConfig: LocationConfig) {
        val newCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                positions.tryEmit(location.toPosition())
            }
        }
        val request = LocationRequest.Builder(
            locationConfig.accuracy.toFusedPriority(),
            locationConfig.intervalSeconds * 1000L,
        )
            .setMinUpdateDistanceMeters(locationConfig.distanceMeters.toFloat())
            .build()
        client.requestLocationUpdates(request, newCallback, Looper.getMainLooper())
        callback = newCallback
        Log.log("Location updates started")
    }

    private fun stopUpdates() {
        callback?.let {
            client.removeLocationUpdates(it)
            Log.log("Location updates stopped")
        }
        callback = null
    }

    // Each request has its own token: a new one (a heartbeat tick) never cancels one still running (an SOS, the
    // final fix before a stop), whose caller would then wait forever. Each ends by itself after LOCATION_FETCH_TIMEOUT.
    private suspend fun awaitCurrentLocation(): Location? {
        val token = CancellationTokenSource()
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setDurationMillis(LOCATION_FETCH_TIMEOUT.inWholeMilliseconds)
            .build()
        return suspendCancellableCoroutine { continuation ->
            client.getCurrentLocation(request, token.token)
                .addOnSuccessListener {
                    if (continuation.isActive) continuation.resume(it)
                }
                .addOnFailureListener {
                    if (continuation.isActive) continuation.resume(null)
                }
            continuation.invokeOnCancellation { token.cancel() }
        }
    }

    private suspend fun awaitLastLocation(): Location? = suspendCancellableCoroutine { continuation ->
        client.lastLocation
            .addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
            .addOnFailureListener { if (continuation.isActive) continuation.resume(null) }
    }

    private fun Location.toPosition(): Position = Position(
        latitude = latitude,
        longitude = longitude,
        accuracy = accuracy.toDouble().takeIf { hasAccuracy() && it.isFinite() },
        time = time,
        altitude = altitude.takeIf { hasAltitude() && it.isFinite() },
        speed = speed.toDouble().takeIf { hasSpeed() && it.isFinite() },
        bearing = bearing.toDouble().takeIf { hasBearing() && it.isFinite() },
    )
}

private fun Accuracy.toFusedPriority(): Int = when (this) {
    Accuracy.HIGHEST, Accuracy.HIGH -> Priority.PRIORITY_HIGH_ACCURACY
    Accuracy.MEDIUM -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
    Accuracy.LOW -> Priority.PRIORITY_LOW_POWER
}
