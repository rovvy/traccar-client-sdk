package org.traccar.client

import android.app.NotificationManager
import android.content.Context
import androidx.core.content.edit
import androidx.core.content.getSystemService
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Tracking is on but Android does not let its service run. A notice tells the rider, a tap opens the app, which starts
 * the service. Each heartbeat that is refused again would alert again, so what it said and when is kept on the phone and
 * it says the same again only after [NOTICE_AGAIN]. Its wording comes from the app ([NoticeTexts.blocked]); none, no notice.
 */
internal object ServiceRefusal {
    private const val NOTICE_ID = 0x7AC2
    private const val SHOWN_AT_KEY = "blocked-notice-at"
    private const val SHOWN_TITLE_KEY = "blocked-notice-title"

    private var refused = false

    /** The service runs after a refusal in this process: what was asked of Android meanwhile may not have been given. */
    val over = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    @Synchronized
    fun begin(context: Context) {
        refused = true
        // the rider looks at the app, which says what is wrong
        if (AppFront.visible) return
        val preferences = preferences(context)
        val now = System.currentTimeMillis()
        val (title, text) = TrackerService.loadTexts(context)?.blocked(isLocationOff(context)) ?: return
        // Location is on again and the service still refused: the notice must not go on saying that it is off
        val shownAt = if (preferences.getString(SHOWN_TITLE_KEY, null) == title) preferences.getLong(SHOWN_AT_KEY, 0) else 0
        if (!noticeDue(shownAt, now) || !showTapNotice(context, NOTICE_ID, title, text)) return
        preferences.edit { putLong(SHOWN_AT_KEY, now).putString(SHOWN_TITLE_KEY, title) }
    }

    /** The service runs, or tracking stopped. */
    @Synchronized
    fun end(context: Context, running: Boolean) {
        if (refused && running) over.tryEmit(Unit)
        refused = false
        val preferences = preferences(context)
        if (!preferences.contains(SHOWN_AT_KEY)) return
        context.getSystemService<NotificationManager>()?.cancel(NOTICE_ID)
        preferences.edit { remove(SHOWN_AT_KEY).remove(SHOWN_TITLE_KEY) }
    }

    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
}

private val NOTICE_AGAIN = 3.hours

/** Whether the notice last shown at [shownAt] (0: not shown) is shown at [now]; a clock set back counts as due. */
internal fun noticeDue(shownAt: Long, now: Long): Boolean =
    shownAt == 0L || now - shownAt !in 0 until NOTICE_AGAIN.inWholeMilliseconds

/**
 * Location updates while tracking moves: [start]s them, and asks for them again once the service runs after a refusal
 * (the refused time may have been one without location, when Android gives no updates, also not later).
 */
internal suspend fun keepLocationUpdates(start: () -> Unit, stop: () -> Unit) {
    whenLocationAllowed(start)
    ServiceRefusal.over.collect {
        stop()
        whenLocationAllowed(start)
    }
}

internal inline fun whenLocationAllowed(block: () -> Unit) = try {
    block()
} catch (e: SecurityException) {
    Log.log("Location permission missing: $e")
}
