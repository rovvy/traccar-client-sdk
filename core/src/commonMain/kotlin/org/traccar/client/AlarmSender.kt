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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Told when a raised alarm was sent, so a platform can tell the person. */
internal fun interface AlarmListener {
    fun sent(alarm: RaisedAlarm)
}

/**
 * Sends the raised alarm ([State.alarm]) and keeps trying until the server takes it, with tracking on or off. It lives
 * as long as its tracker: the next one (a new config, or after a restart) goes on with the alarm as the phone kept it.
 * A copy the server gets twice carries the same time, so it can tell.
 */
internal class AlarmSender(
    private val stateStore: StateStore,
    private val locationSource: LocationSource,
    private val batteryProcessor: PositionProcessor,
    private val uploader: Uploader,
    private val network: NetworkMonitor,
    private val listener: AlarmListener,
    scope: CoroutineScope,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private enum class Answer { TAKEN, REFUSED, NONE }

    init {
        scope.launch {
            // a new alarm ends the work for the one before
            stateStore.state.map { it.alarm?.time }.distinctUntilChanged().collectLatest { time -> time?.let { send(it) } }
        }
    }

    /** The alarm raised at [time], null once another took its place. */
    private fun alarm(time: Long): RaisedAlarm? = stateStore.state.value.alarm?.takeIf { it.time == time }

    private suspend fun change(time: Long, change: (RaisedAlarm) -> RaisedAlarm): RaisedAlarm? {
        stateStore.update { state -> state.alarm?.takeIf { it.time == time }?.let { state.copy(alarm = change(it)) } ?: state }
        return alarm(time)
    }

    private suspend fun send(time: Long) {
        val alarm = alarm(time) ?: return
        if (alarm.waiting) {
            // switched off, or ended by the phone, for hours: it would reach the server as a new emergency
            val silent = now() - (alarm.triedAt ?: time)
            if (silent > GIVE_UP.inWholeMilliseconds) return giveUp(time, "not tried for ${silent.milliseconds.inWholeMinutes} min")
            sendUntilTaken(time)
        }
        sendMissingPlace(time)
    }

    /** With the best place the phone has at each try, and without one when it has none. */
    private suspend fun sendUntilTaken(time: Long) {
        var tries = 0
        var networkBack = false
        var refusedSince: Long? = null
        while (true) {
            val alarm = alarm(time) ?: return
            // a network that just came back may not stay: the alarm goes at once with what is at hand
            val place = if (networkBack || alarm.placeAge() < PLACE_AGAIN) alarm.place else findPlace(alarm)
            val ready = change(time) { it.copy(place = place, triedAt = now()) } ?: return
            val answer = attempt(ready)
            if (answer == Answer.TAKEN) return taken(ready)
            refusedSince = if (answer == Answer.REFUSED) refusedSince ?: now() else null
            if (refusedSince != null && now() - refusedSince > GIVE_UP.inWholeMilliseconds) return giveUp(time, "refused")
            networkBack = waitToTry(++tries, answer)
            if (networkBack) tries = 0
        }
    }

    private fun RaisedAlarm.placeAge(): Duration = place?.let { (now() - it.time).milliseconds } ?: Duration.INFINITE

    /** It went without a place: the place follows, if the phone finds one soon. */
    private suspend fun sendMissingPlace(time: Long) {
        while (true) {
            val alarm = alarm(time) ?: return
            if (alarm.place != null || now() - (alarm.sentAt ?: return) > RaisedAlarm.PLACE_LIMIT.inWholeMilliseconds) return
            val place = findPlace(alarm)
            if (place != null && attempt(alarm.copy(place = place)) == Answer.TAKEN) {
                Log.log("Alarm: its place sent")
                change(time) { it.copy(place = place) }
                return
            }
            delay(MISSING_PLACE_AGAIN)
        }
    }

    private suspend fun findPlace(alarm: RaisedAlarm): Position? =
        alarm.bestPlace(listOf(alarm.place, locationSource.fetchOrNull(), stateStore.state.value.lastAcceptedLocation), now())

    private suspend fun attempt(alarm: RaisedAlarm): Answer = try {
        val position = alarm.position()
        val taken = withTimeoutOrNull(TRY_LIMIT) { uploader.upload(batteryProcessor.process(position) ?: position) }
        when {
            taken == true -> Answer.TAKEN
            taken == false && trackerStatus.value.noAnswerSince == null -> Answer.REFUSED
            else -> Answer.NONE
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: TrackingEndedException) {
        Answer.REFUSED
    } catch (e: Exception) {
        Log.log("Alarm not sent: $e")
        Answer.NONE
    }

    private suspend fun taken(alarm: RaisedAlarm) {
        Log.log(alarm.place?.let { "Alarm sent, its place ${(now() - it.time) / 1000} s old" } ?: "Alarm sent without a place")
        // a new config may end this sender now: the alarm counts as sent all the same, and the person hears of it
        withContext(NonCancellable) { change(alarm.time) { it.copy(sentAt = now()) }?.let(listener::sent) }
    }

    private suspend fun giveUp(time: Long, why: String) {
        Log.log("Alarm given up: $why")
        change(time) { it.copy(dropped = true) }
    }

    /** Waits until the next try. -> whether the network came back meanwhile, which ends the wait. */
    private suspend fun waitToTry(tries: Int, answer: Answer): Boolean {
        val online = network.isOnline.value
        val wait = when {
            !online -> OFFLINE_WAIT
            answer == Answer.REFUSED -> doubling(tries, REFUSED_WAIT)
            else -> doubling(tries, NO_ANSWER_WAIT)
        }
        Log.log("Alarm not sent${if (online) "" else ", no network"}: next try in $wait")
        return withTimeoutOrNull(wait) { network.isOnline.drop(if (online) 1 else 0).first { it } } != null
    }

    private fun doubling(tries: Int, longest: Duration): Duration =
        (FIRST_WAIT * (1 shl (tries - 1).coerceAtMost(10))).coerceAtMost(longest)

    companion object {
        /** An alarm the phone could not try for this long, or the server refused for as long, is given up. */
        val GIVE_UP = 2.hours

        /** A place at hand older than this is looked for again before a try. */
        private val PLACE_AGAIN = 2.minutes
        private val MISSING_PLACE_AGAIN = 15.seconds

        /** One try; the answer may be lost on a weak connection, and another copy does no harm. */
        private val TRY_LIMIT = 45.seconds
        private val FIRST_WAIT = 5.seconds
        private val NO_ANSWER_WAIT = 30.seconds
        private val REFUSED_WAIT = 5.minutes

        /** Tried now and then also without a network, in case the phone is wrong about that. */
        private val OFFLINE_WAIT = 2.minutes
    }
}
