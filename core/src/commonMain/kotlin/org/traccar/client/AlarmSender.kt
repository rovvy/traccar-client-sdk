package org.traccar.client

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Told when a raised alarm was sent or given up, so a platform can tell the person. */
internal fun interface AlarmListener {
    fun ended(alarm: RaisedAlarm)
}

/**
 * Sends the raised alarm ([State.alarm]) and keeps trying until the server takes it, with tracking on or off. A try goes
 * with the best place at hand: the search for a better one runs beside it, and one found later follows. The sender lives
 * as long as its tracker: the next one (a new config, or after a restart) goes on with the alarm as the phone kept it.
 * A copy the server gets twice carries the same time, so it can tell.
 */
internal class AlarmSender(
    private val stateStore: StateStore,
    private val locationSource: LocationSource,
    private val batteryProcessor: PositionProcessor,
    private val upload: suspend (position: Position, deviceId: String) -> UploadAnswer,
    private val network: NetworkMonitor,
    private val listener: AlarmListener,
    scope: CoroutineScope,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    init {
        scope.launch {
            // a new alarm ends the work for the one before
            stateStore.state.map { it.alarm?.time }.distinctUntilChanged().collectLatest { time -> time?.let { work(it) } }
        }
    }

    /** The alarm raised at [time], null once another took its place. */
    private fun alarm(time: Long): RaisedAlarm? = stateStore.state.value.raised(time)

    private suspend fun change(time: Long, change: (RaisedAlarm) -> RaisedAlarm): RaisedAlarm? {
        stateStore.update { state -> state.raised(time)?.let { state.copy(alarm = change(it)) } ?: state }
        return alarm(time)
    }

    private suspend fun work(time: Long) {
        val alarm = alarm(time)?.takeIf { !it.done } ?: return
        if (alarm.waiting) coroutineScope {
            val search = launch { keepPlace(time) }
            // a moment for a good place, no longer: without one the alarm goes all the same
            withTimeoutOrNull(PLACE_WAIT - age(time)) { stateStore.state.first { it.raised(time)?.hasGoodPlace() != false } }
            sendUntilTaken(time)
            search.cancel()
        }
        while (findBetterPlace(time)) sendUntilTaken(time)
        change(time) { it.copy(done = true) }
    }

    private suspend fun sendUntilTaken(time: Long) {
        var tries = 0
        var last: UploadAnswer? = null
        var refusedSince: Long? = null
        while (true) {
            val alarm = alarm(time) ?: return
            if (age(time) > KEPT) return giveUp(time, "raised ${age(time).inWholeHours} hours ago")
            val answer = attempt(alarm)
            if (answer == UploadAnswer.TAKEN) return taken(alarm)
            if (answer != last) tries = 0
            last = answer
            refusedSince = if (answer == UploadAnswer.REFUSED) refusedSince ?: now() else null
            if (refusedSince != null && age(refusedSince) > REFUSED_FOR) return giveUp(time, "refused")
            if (waitToTry(++tries, answer)) tries = 0
        }
    }

    private suspend fun attempt(alarm: RaisedAlarm): UploadAnswer {
        val position = alarm.position()
        return try {
            upload(batteryProcessor.process(position) ?: position, alarm.deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackingEndedException) {
            UploadAnswer.REFUSED
        } catch (e: Exception) {
            Log.log("Alarm not sent: $e")
            UploadAnswer.NONE
        }
    }

    /** Waits until the next try. -> whether the network came back meanwhile, which ends the wait. */
    private suspend fun waitToTry(tries: Int, answer: UploadAnswer): Boolean {
        val online = network.isOnline.value
        val longest = when (answer) {
            UploadAnswer.NONE -> NO_ANSWER_WAIT
            UploadAnswer.BUSY -> BUSY_WAIT
            else -> REFUSED_WAIT
        }
        val wait = if (online) (FIRST_WAIT * (1 shl (tries - 1).coerceAtMost(10))).coerceAtMost(longest) else OFFLINE_WAIT
        Log.log("Alarm not sent${if (online) "" else ", no network"}: next try in $wait")
        return withTimeoutOrNull(wait) { network.isOnline.drop(if (online) 1 else 0).first { it } } != null
    }

    // a new config may end this sender now: the alarm counts as sent all the same, and the person hears of it
    private suspend fun taken(alarm: RaisedAlarm) = withContext(NonCancellable) {
        val first = alarm.sentAt == null
        val place = alarm.place?.let { "its place ${(now() - it.time) / 1000} s old" } ?: "without a place"
        Log.log(if (first) "Alarm sent, $place" else "Alarm: $place, sent too")
        val sent = change(alarm.time) {
            val found = it.place != alarm.place // while the request was on its way
            it.copy(sentAt = it.sentAt ?: now(), placeSent = alarm.place != null, placeWaits = found, done = !found && it.hasGoodPlace())
        }
        if (first) tell(sent)
    }

    private suspend fun giveUp(time: Long, why: String) {
        Log.log("Alarm given up: $why")
        tell(change(time) { it.copy(done = true) }?.takeIf { it.dropped })
    }

    private fun tell(alarm: RaisedAlarm?) {
        runCatching { alarm?.let(listener::ended) }.onFailure { Log.log("Alarm: not told: $it") }
    }

    /**
     * Keeps the best place at hand in the waiting alarm. The longer it waits, the less often the phone looks: a night
     * without signal must not empty the battery.
     */
    private suspend fun keepPlace(time: Long) {
        offer(time, positionOrNull { locationSource.lastKnown() })
        while (true) {
            val alarm = alarm(time) ?: return
            val pause = (age(time) / 10).coerceIn(PLACE_RETRY, RaisedAlarm.PLACE_LIMIT)
            if (!alarm.hasPlace(maxOf(pause, FRESH))) offer(time, locationSource.fetchOrNull())
            delay(pause)
        }
    }

    private suspend fun offer(time: Long, found: Position?) {
        val alarm = alarm(time) ?: return
        val best = alarm.best(found)
        // sent meanwhile: its place stays the one that went
        if (best != alarm.place) change(time) { if (it.waiting) it.copy(place = best) else it }
    }

    /** It went without a good place: looks for one for a while. -> whether a better one is to be sent. */
    private suspend fun findBetterPlace(time: Long): Boolean {
        while (true) {
            val alarm = alarm(time)?.takeIf { !it.done } ?: return false
            if (alarm.placeWaits) return true
            if (age(alarm.sentAt ?: return false) > RaisedAlarm.PLACE_LIMIT) return false
            val found = alarm.copy(place = alarm.best(locationSource.fetchOrNull()), placeWaits = true)
            // a rough one is worth sending only when there was none
            if (found.place != alarm.place && (alarm.place == null || found.hasGoodPlace())) change(time) { found } else delay(PLACE_RETRY)
        }
    }

    private fun RaisedAlarm.best(found: Position?): Position? =
        bestPlace(listOf(place, found, stateStore.state.value.lastAcceptedLocation), now())

    private fun RaisedAlarm.hasGoodPlace(): Boolean = hasPlace(FRESH)

    /** It has a place that is exact and at most [old]. */
    private fun RaisedAlarm.hasPlace(old: Duration): Boolean =
        place != null && (place.accuracy ?: Double.MAX_VALUE) <= EXACT_METERS && age(place.time) <= old

    // never negative: the phone's clock may have been set back, and a fix carries the satellites' time
    private fun age(time: Long): Duration = (now() - time).milliseconds.coerceAtLeast(Duration.ZERO)

    companion object {
        /** Not sent this long after it was raised, an alarm is given up. The server gets that time: a late one says so. */
        private val KEPT = 24.hours

        /** A server that refuses it for this long never takes it. */
        private val REFUSED_FOR = 2.hours

        /** A place this exact and this old still says where the person is. */
        private const val EXACT_METERS = 100.0
        private val FRESH = 2.minutes

        /** The longest an alarm waits for a good place before it goes. */
        private val PLACE_WAIT = 5.seconds
        private val PLACE_RETRY = 15.seconds

        /** The waits between tries: the first, doubled each time up to the longest for the kind of answer. */
        private val FIRST_WAIT = 5.seconds
        private val NO_ANSWER_WAIT = 30.seconds
        private val BUSY_WAIT = 1.minutes
        private val REFUSED_WAIT = 5.minutes

        /** Tried now and then also without a network, in case the phone is wrong about that. */
        private val OFFLINE_WAIT = 2.minutes
    }
}
