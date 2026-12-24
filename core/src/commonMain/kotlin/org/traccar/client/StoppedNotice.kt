package org.traccar.client

import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.Flow

/**
 * A notice that tracking has stopped, for a phone that ends an app without telling it (iPhone): it is planned
 * [STOPPED_NOTICE_AFTER] ahead and moved on for as long as the app runs, so it shows only once the app no longer does.
 */
internal val STOPPED_NOTICE_AFTER = 20.minutes
internal val STOPPED_NOTICE_MOVE = 5.minutes

/** What that notice says, null when there is none: tracking is off or only a test, or the app gave no words. */
internal fun stoppedNotice(state: State, status: TrackerStatus, texts: NoticeTexts?): Pair<String, String>? =
    texts?.takeIf { state.forGood }?.blocked(status.locationOff)?.takeIf { (_, text) -> text.isNotBlank() }

/** Calls [plan] at once and then every [STOPPED_NOTICE_MOVE], until cancelled. [signs] of life as in [awaitDue]. */
internal suspend fun keepAhead(
    signs: Flow<*>,
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    plan: () -> Unit,
) {
    while (true) {
        plan()
        awaitDue(signs, from = now(), STOPPED_NOTICE_MOVE, now)
    }
}
