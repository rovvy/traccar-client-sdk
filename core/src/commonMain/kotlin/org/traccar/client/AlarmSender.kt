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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
    /** Where the requests run: a stalled one ends only at its time limit, and neither a new alarm nor a new config waits for it. */
    private val requests: CoroutineScope = CoroutineScope(SupervisorJob()),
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
        if (alarm(time)?.done != false) return
        if (alarm(time)?.waiting == true) coroutineScope {
            val search = launch { keepPlace(time) }
            // a moment for a fresh place, no longer: without one the alarm goes all the same
            withTimeoutOrNull(PLACE_WAIT) { stateStore.state.first { it.raised(time)?.hasFreshPlace() != false } }
            sendUntilTaken(time)
            search.cancel()
        }
        if (findBetterPlace(time)) sendUntilTaken(time)
        change(time) { it.copy(done = true) }
    }

    private suspend fun sendUntilTaken(time: Long) {
        var tries = 0
        var last: UploadAnswer? = null
        var refusedSince: Long? = null
        while (true) {
            val alarm = alarm(time) ?: return
            // switched off, or the app kept from running, for hours: it would reach the server as a new emergency
            val silent = (now() - (alarm.triedAt ?: time)).milliseconds
            if (silent > GIVE_UP) return giveUp(time, "not tried for ${silent.inWholeMinutes} min")
            change(time) { it.copy(triedAt = now()) }
            val answer = attempt(alarm)
            if (answer == UploadAnswer.TAKEN) return taken(alarm)
            if (answer != last) tries = 0
            last = answer
            refusedSince = if (answer == UploadAnswer.REFUSED) refusedSince ?: now() else null
            if (refusedSince != null && now() - refusedSince > GIVE_UP.inWholeMilliseconds) return giveUp(time, "refused")
            if (waitToTry(++tries, answer)) tries = 0
        }
    }

    private suspend fun attempt(alarm: RaisedAlarm): UploadAnswer {
        val position = alarm.position()
        val request = requests.async { upload(batteryProcessor.process(position) ?: position, alarm.deviceId) }
        return try {
            request.await()
        } catch (e: CancellationException) {
            request.cancel()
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
        val wait = when {
            !online -> OFFLINE_WAIT
            else -> (FIRST_WAIT * (1 shl (tries - 1).coerceAtMost(10)))
                .coerceAtMost(if (answer == UploadAnswer.NONE) NO_ANSWER_WAIT else ANSWERED_WAIT)
        }
        Log.log("Alarm not sent${if (online) "" else ", no network"}: next try in $wait")
        return withTimeoutOrNull(wait) { network.isOnline.drop(if (online) 1 else 0).first { it } } != null
    }

    // a new config may end this sender now: the alarm counts as sent all the same, and the person hears of it
    private suspend fun taken(alarm: RaisedAlarm) = withContext(NonCancellable) {
        val first = alarm.sentAt == null
        val place = alarm.place?.let { "its place ${(now() - it.time) / 1000} s old" } ?: "without a place"
        Log.log(if (first) "Alarm sent, $place" else "Alarm: $place, sent too")
        val sent = change(alarm.time) {
            it.copy(place = alarm.place, placeWaits = false, sentAt = it.sentAt ?: now(), done = !first || alarm.hasFreshPlace())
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
            val pause = ((now() - time).milliseconds / 10).coerceIn(PLACE_RETRY, RaisedAlarm.PLACE_LIMIT)
            if (alarm.placeAge(now()) >= maxOf(pause, FRESH)) offer(time, locationSource.fetchOrNull())
            delay(pause)
        }
    }

    private suspend fun offer(time: Long, found: Position?) {
        val alarm = alarm(time) ?: return
        val best = alarm.best(found)
        // sent meanwhile: its place stays the one that went
        if (best != alarm.place) change(time) { if (it.waiting) it.copy(place = best) else it }
    }

    /** It went without a place, or with an old one: looks for a better one for a while. -> whether one is to be sent. */
    private suspend fun findBetterPlace(time: Long): Boolean {
        while (true) {
            val alarm = alarm(time)?.takeIf { !it.done } ?: return false
            if (alarm.placeWaits) return true
            if (now() - (alarm.sentAt ?: return false) > RaisedAlarm.PLACE_LIMIT.inWholeMilliseconds) return false
            val best = alarm.best(locationSource.fetchOrNull())
            if (best != alarm.place) change(time) { it.copy(place = best, placeWaits = true) } else delay(PLACE_RETRY)
        }
    }

    private fun RaisedAlarm.best(found: Position?): Position? =
        bestPlace(listOf(place, found, stateStore.state.value.lastAcceptedLocation), now())

    private fun RaisedAlarm.hasFreshPlace(): Boolean = placeAge(now()) <= FRESH

    companion object {
        /** An alarm the phone could not try for this long, or the server refused for as long, is given up. */
        val GIVE_UP = 2.hours

        /** A place this old still says where the person is. */
        private val FRESH = 2.minutes

        /** The longest an alarm waits for a fresh place before it goes. */
        private val PLACE_WAIT = 5.seconds
        private val PLACE_RETRY = 15.seconds

        private val FIRST_WAIT = 5.seconds
        private val NO_ANSWER_WAIT = 30.seconds

        /** A server that answers, but does not take it, is asked less often. */
        private val ANSWERED_WAIT = 5.minutes

        /** Tried now and then also without a network, in case the phone is wrong about that. */
        private val OFFLINE_WAIT = 2.minutes
    }
}
