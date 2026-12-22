package org.traccar.client

import android.app.NotificationManager
import android.content.Context
import androidx.core.content.edit
import androidx.core.content.getSystemService

/**
 * Tells the rider that tracking is on but Android does not let its service run; a tap opens the app, which starts it.
 * Shown once until the service runs or tracking stops, also when the rider swipes it away or the app's process ends
 * meanwhile: each heartbeat that is refused again would otherwise alert again. Its wording comes from the app
 * ([NoticeTexts.blockedTitle]); none, no notice.
 */
internal object BlockedNotice {
    private const val ID = 0x7AC2
    private const val SHOWN_KEY = "blocked-notice-shown"

    @Synchronized
    fun show(context: Context) {
        // the rider looks at the app, which says what is wrong
        if (AppFront.visible) return
        val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        if (preferences.getBoolean(SHOWN_KEY, false)) return
        val texts = TrackerService.loadTexts(context) ?: return
        if (showTapNotice(context, ID, texts.blockedTitle, texts.blockedText)) preferences.edit { putBoolean(SHOWN_KEY, true) }
    }

    @Synchronized
    fun clear(context: Context) {
        val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        if (!preferences.getBoolean(SHOWN_KEY, false)) return
        context.getSystemService<NotificationManager>()?.cancel(ID)
        preferences.edit { remove(SHOWN_KEY) }
    }
}
