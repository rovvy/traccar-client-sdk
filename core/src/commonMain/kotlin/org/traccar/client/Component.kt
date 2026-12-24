package org.traccar.client

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal val LOCATION_FETCH_TIMEOUT: Duration = 30.seconds

interface LocationSource {
    val positions: Flow<Position>
    suspend fun fetchOnce(): Position?

    /** What the phone knows without looking, which may be old. */
    suspend fun lastKnown(): Position? = null
}

/** [LocationSource.fetchOnce] for work that goes on without a fix. */
internal suspend fun LocationSource.fetchOrNull(): Position? = positionOrNull { fetchOnce() }

/** What [ask] gives: null also when it fails or never answers. */
internal suspend fun positionOrNull(ask: suspend () -> Position?): Position? = try {
    withTimeoutOrNull(LOCATION_FETCH_TIMEOUT + 5.seconds) { ask() }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.log("No fix: $e")
    null
}

internal enum class LocationMode { Off, Active, Stationary }

internal fun State.locationMode(): LocationMode = when {
    !enabled -> LocationMode.Off
    paused -> LocationMode.Stationary
    else -> LocationMode.Active
}

/**
 * [locationMode] for a phone that lets the app run only while its location updates do (iPhone): they stay on for an open
 * alarm with tracking off too.
 */
internal fun State.awakeMode(): LocationMode =
    locationMode().let { if (it == LocationMode.Off && alarmOpen) LocationMode.Stationary else it }

interface SignalSource {
    val signals: Flow<Signal>
}

fun interface PositionProcessor {
    suspend fun process(position: Position): Position?
}

class ComponentCoroutineScope : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default)

/**
 * [block] with each value of [values] from this call on: with a plain launch, one sent before the coroutine runs is lost,
 * such as the event Android started the app for.
 */
internal fun <T> CoroutineScope.listen(values: Flow<T>, block: suspend (T) -> Unit): Job =
    launch(start = CoroutineStart.UNDISPATCHED) { values.collect(block) }

internal fun <T> CoroutineScope.observeState(
    state: StateFlow<State>,
    select: (State) -> T,
    inactive: T,
    block: suspend (T) -> Unit,
): Job = observeLatest(state.map(select), inactive, block)

/** [block] with each new value of [values], ending the one before; with [inactive] when the scope ends. */
internal fun <T> CoroutineScope.observeLatest(values: Flow<T>, inactive: T, block: suspend (T) -> Unit): Job = launch {
    try {
        values.distinctUntilChanged().collectLatest(block)
    } finally {
        block(inactive)
    }
}
