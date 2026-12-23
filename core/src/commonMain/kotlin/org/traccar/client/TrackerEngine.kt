package org.traccar.client

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class TrackerEngine internal constructor(
    private val stateStore: StateStore,
    private val queue: PositionQueue,
    private val network: NetworkMonitor,
    private val locationSource: LocationSource,
    signalSources: List<SignalSource>,
    private val processors: List<PositionProcessor>,
    private val uploader: Uploader,
    private val buffer: Boolean,
    scope: CoroutineScope,
    /** Positions sent in one request when several wait (Config.batchSize). */
    private val batchSize: Int = 1,
    private val initialBackoff: Duration = 5.seconds,
    private val maxBackoff: Duration = 5.minutes,
    /**
     * The longest wait between sends that get no answer while moving: the phone says it is online but the signal is
     * too weak, and may be good again for a minute only. At rest, and when the server refuses, [maxBackoff] applies.
     */
    private val movingBackoff: Duration = 1.minutes,
    /**
     * While moving (not paused), a heartbeat tick sends a position when nothing went out for this long. Covers the
     * phone wrongly leaving the stationary state while it stands still (upstream issue #26): the distance rule then
     * keeps every fix back and the stationary heartbeat is off. Zero: off. The platform's heartbeat trigger must
     * tick while not paused too (Android: AlarmHeartbeatTrigger).
     */
    private val activeHeartbeat: Duration = Duration.ZERO,
    /**
     * At rest (paused), two heartbeat fixes in a row farther than this from the rest spot mean the phone moves again,
     * whatever the platform's own signs of it say. Zero: off. Those signs can stay away. Android: the geofence tells
     * only of leaving, so a phone switched off at rest and on again elsewhere is never told. iPhone: the region needs
     * location "Always", and motion can miss a phone on a smooth handlebar mount.
     */
    private val restRadiusMeters: Int = 0,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val mutex = Mutex()
    private val pipelineWakeUp = Channel<Unit>(Channel.CONFLATED)
    private val heartbeatPositions = MutableSharedFlow<Position>(extraBufferCapacity = 4)
    private val lastOutput = MutableStateFlow(now())
    /**
     * The newest fix from the location source, kept or not, and when it arrived (the engine's clock, not the fix's
     * own time, which may come from another clock): an active heartbeat sends it when it arrived recently.
     */
    private val lastIncoming = MutableStateFlow<Pair<Position, Long>?>(null)
    private val pendingMutex = Mutex()
    private var awayFromRest = 0 // heartbeat fixes in a row away from the rest spot (under [mutex])

    init {
        scope.launch { signalSources.map { it.signals }.merge().collect { handle(it) } }
        scope.launch { pipelineLoop() }
        scope.launch { syncLoop() }
        scope.launch {
            stateStore.state.collect { state ->
                updateStatus {
                    val next = it.copy(
                        enabled = state.enabled,
                        paused = state.paused,
                        alarmWaiting = state.alarmWaiting,
                        alarmSentAt = state.alarm?.sentAt.takeIf { state.alarmOpen },
                    )
                    // a new start does not inherit the run before's fix or failed sends (the status is one per process)
                    if (state.enabled && !it.enabled) next.copy(startedAt = now(), lastFixTime = null, noAnswerSince = null) else next
                }
            }
        }
        scope.launch { refreshPending() }
    }

    // one at a time: two counts published out of order would show an old number
    /** Counts the buffer into the status. -> the count. */
    private suspend fun refreshPending(): Int = pendingMutex.withLock {
        val pending = queue.count()
        updateStatus { it.copy(pending = pending) }
        pending
    }

    suspend fun handle(signal: Signal) = mutex.withLock {
        when (signal) {
            Signal.StationaryEnter -> applyStationaryEnter()
            Signal.StationaryExit -> applyStationaryExit()
            Signal.HeartbeatTick -> applyHeartbeatTick()
        }
    }

    private suspend fun applyStationaryEnter() {
        val state = stateStore.state.value
        if (!state.enabled || state.paused) return
        Log.log("StationaryEnter: pausing")
        awayFromRest = 0
        stateStore.update { it.copy(paused = true) }
    }

    private suspend fun applyStationaryExit() {
        val state = stateStore.state.value
        if (!state.enabled || !state.paused) return
        Log.log("StationaryExit: resuming")
        stateStore.update { it.copy(paused = false) }
    }

    private suspend fun applyHeartbeatTick() {
        val state = stateStore.state.value
        if (!state.enabled) return
        if (state.paused) {
            Log.log("HeartbeatTick")
            val fix = locationSource.fetchOrNull()
            emitHeartbeat(fix)
            if (restRadiusMeters <= 0) return
            awayFromRest = if (leftRest(state.lastAcceptedLocation, fix, restRadiusMeters)) awayFromRest + 1 else 0
            if (awayFromRest >= 2) {
                Log.log("Heartbeat: away from the rest spot")
                applyStationaryExit()
            }
            return
        }
        if (activeHeartbeat <= Duration.ZERO) return
        val silent = now() - lastOutput.value
        // a little early still counts (alarm timing); a clock set back counts as due
        if (silent in 0 until activeHeartbeat.inWholeMilliseconds * 9 / 10) return
        Log.log("ActiveHeartbeat: nothing sent for ${silent / 1000}s")
        // a fix the filter dropped since the last output costs no GPS; otherwise ask for one, never waiting forever
        val recent = lastIncoming.value
            ?.takeIf { (_, at) -> at > lastOutput.value && now() - at <= RECENT_FIX.inWholeMilliseconds }?.first
        emitHeartbeat(recent ?: locationSource.fetchOrNull())
    }

    /**
     * The status's last fix time, from the fix's own time: a heartbeat's fix can be the phone's cached last location
     * (fetchOnce falls back to it), which must not count as a new fix. Written at most every [FIX_STEP], so a phone
     * that gives a fix every second does not send a status every second.
     */
    private fun noteFix(position: Position) {
        if (position.latitude == null || position.longitude == null) return
        updateStatus {
            val last = it.lastFixTime
            if (last != null && position.time < last + FIX_STEP.inWholeMilliseconds) it else it.copy(lastFixTime = position.time)
        }
    }

    private suspend fun emitHeartbeat(position: Position?) {
        val heartbeat = (position ?: Position(time = now())).copy(heartbeat = true)
        heartbeatPositions.emit(heartbeat)
    }

    private suspend fun pipelineLoop() {
        merge(locationSource.positions.onEach { lastIncoming.value = it to now() }, heartbeatPositions)
            .onEach(::noteFix)
            .collect { incoming ->
            if (!stateStore.state.value.enabled) return@collect
            var current: Position? = incoming
            for (processor in processors) {
                current = processor.process(current ?: break)
            }
            val final = current ?: return@collect
            lastOutput.value = now()
            updateStatus {
                it.copy(lastPositionTime = final.time, lastLatitude = final.latitude ?: it.lastLatitude, lastLongitude = final.longitude ?: it.lastLongitude)
            }
            if (buffer) {
                queue.enqueue(final)
                refreshPending()
                pipelineWakeUp.trySend(Unit)
            } else {
                try {
                    uploader.upload(final)
                } catch (e: TrackingEndedException) {
                    endTracking()
                }
            }
        }
    }

    private suspend fun syncLoop() {
        var backoff = initialBackoff
        // positions sent since a send left others waiting (a backlog after a time without network), for support
        var drained = 0
        while (currentCoroutineContext().isActive) {
            val pending = queue.peek(batchSize.coerceIn(1, MAX_BATCH))
            when {
                pending.isEmpty() -> pipelineWakeUp.receive()
                !network.isOnline.value -> {
                    Log.log("Offline, waiting for network")
                    updateStatus { it.copy(waitingForNetwork = true) }
                    try {
                        network.isOnline.first { it }
                    } finally {
                        updateStatus { it.copy(waitingForNetwork = false) }
                    }
                    Log.log("Network restored")
                    backoff = initialBackoff
                }
                else -> {
                    // an alarm goes first: on a weak connection the positions would slow it down
                    withTimeoutOrNull(ALARM_FIRST) { stateStore.state.first { !it.alarmWaiting } }
                    // never more than was given: removing rows that were not sent would lose them
                    val sent = try {
                        uploader.upload(pending).coerceIn(0, pending.size)
                    } catch (e: TrackingEndedException) {
                        endTracking()
                        continue
                    }
                    if (sent > 0) {
                        queue.remove(sent)
                        val left = refreshPending()
                        // a backlog in two lines, when it starts and once it is sent; a single position as usual says
                        // nothing (one line a send would push the rest out of the log during a long backlog)
                        if (left > 0 && drained == 0) Log.log("Backlog: sent $sent, $left waiting")
                        drained = if (left > 0 || drained > 0 || sent > 1) drained + sent else 0
                        if (left == 0 && drained > 0) {
                            Log.log("Backlog sent: $drained positions")
                            drained = 0
                        }
                        backoff = initialBackoff
                    } else {
                        val moving = stateStore.state.value.locationMode() == LocationMode.Active
                        val short = moving && trackerStatus.value.noAnswerSince != null
                        val wait = if (short) backoff.coerceAtMost(movingBackoff) else backoff
                        Log.log("Upload failed, retrying in $wait")
                        backoff = if (waitToRetry(wait)) initialBackoff else (wait * 2).coerceAtMost(maxBackoff)
                    }
                }
            }
        }
    }

    /**
     * Waits [time], or until the network comes back or the phone moves (it leaves its rest, or tracking starts).
     * -> whether one of these ended it.
     */
    private suspend fun waitToRetry(time: Duration): Boolean = withTimeoutOrNull(time) {
        merge(
            network.isOnline.drop(1).filter { it },
            stateStore.state.map { it.locationMode() == LocationMode.Active }.distinctUntilChanged().drop(1).filter { it },
        ).first()
    } != null

    /**
     * The server says this device's tracking has ended ([TrackingEndedException]): tracking stops as a stop by hand
     * does (also with the app closed, where no stop alarm runs), and the positions still waiting go, since the server
     * takes none of them.
     */
    private suspend fun endTracking() {
        Log.log("Tracking ended by the server: stopping")
        // stopped first, so no new position is queued meanwhile and a rebuild that cancels this leaves tracking off
        stateStore.update { it.copy(enabled = false, paused = false) }
        queue.remove(queue.count())
        refreshPending()
    }

    internal companion object {
        /** A dropped fix older than this is not sent as a heartbeat: a new fix is asked for instead. */
        val RECENT_FIX = 1.minutes

        /** At most this many in one request, whatever the config says (a server may keep fewer and still answer 2xx). */
        const val MAX_BATCH = 500

        /** The status's last fix time moves in steps of at least this much. */
        val FIX_STEP = 30.seconds

        /** The longest a waiting alarm holds the positions back at each send. */
        val ALARM_FIRST = 30.seconds
    }
}
