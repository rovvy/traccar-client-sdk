package org.traccar.client

import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge

/**
 * A notice that tracking has stopped, for a phone that ends an app without telling it (iPhone): it is planned
 * [STOPPED_NOTICE_AFTER] ahead and moved on for as long as the app runs, so it shows only once the app no longer does.
 */
internal val STOPPED_NOTICE_AFTER = 20.minutes
internal val STOPPED_NOTICE_MOVE = 5.minutes

/** What that notice says, null when there is none: tracking is off or only a test, or the app gave no words. */
internal fun stoppedNotice(state: State, status: TrackerStatus, texts: NoticeTexts?): Pair<String, String>? =
    texts?.takeIf { state.forGood }?.blocked(status.locationOff)?.takeIf { (_, text) -> text.isNotBlank() }

/**
 * Calls [plan] now and then at most every [STOPPED_NOTICE_MOVE], until cancelled: by a timer, and at [signs] of life as
 * well, since a timer can be late on a sleeping phone.
 */
internal suspend fun keepAhead(
    signs: Flow<*>,
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    plan: () -> Unit,
) {
    val ticks = flow {
        while (true) {
            emit(Unit)
            delay(STOPPED_NOTICE_MOVE)
        }
    }
    var planned: Long? = null
    merge(ticks, signs).collect {
        val time = now()
        // a clock set back counts as due
        if (planned?.let { time - it in 0 until STOPPED_NOTICE_MOVE.inWholeMilliseconds } == true) return@collect
        planned = time
        plan()
    }
}
