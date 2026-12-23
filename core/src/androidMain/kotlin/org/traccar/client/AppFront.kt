package org.traccar.client

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import kotlinx.coroutines.flow.MutableSharedFlow

/** Whether one of the app's screens is on the phone's screen, and when one comes to the front. */
internal object AppFront : Application.ActivityLifecycleCallbacks {

    private var started = 0 // main thread only

    @Volatile
    var visible = false
        private set

    /** The app came to the front: Android lets it start its tracking service now. */
    val opened = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    fun watch(context: Context) {
        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        started++
        visible = true
        TrackerService.clearAlarmNotice(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        opened.tryEmit(Unit)
    }

    override fun onActivityStopped(activity: Activity) {
        started--
        visible = started > 0
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
