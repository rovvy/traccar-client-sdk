package org.traccar.client

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.content.getSystemService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes

/**
 * Lets the app run for an alarm (an SOS) that waits, whenever the phone has a network. The tracking service does that
 * too, but Android does not let it start with Location switched off, or in the background without location "all the
 * time"; and this starts the app again after the phone ended it or was restarted. The [AlarmSender] does the sending.
 */
class AlarmJob : JobService() {

    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        Log.log("Alarm job started")
        work = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // no tracker: the phone's storage is full
            val ended = withTimeoutOrNull(RUN_TIME) { sharedTracker()?.state?.first { !it.alarmWaiting } } != null
            jobFinished(params, !ended)
        }
        return true
    }

    /** The network is gone, or the job's time is over: true, to be started again. */
    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }

    internal companion object {
        private const val ID = 0x7AC4

        /**
         * On a network that gets nothing through the job ends itself after this long: one that Android had to stop no
         * longer runs while the phone sleeps.
         */
        private val RUN_TIME = 2.minutes

        /** Until the next run, longer by as much each time. The shortest Android takes. */
        private const val PAUSE_MS = 10_000L

        fun schedule(context: Context) {
            val scheduler = context.getSystemService<JobScheduler>() ?: return
            if (scheduler.getPendingJob(ID) != null) return // it may be the one that started the app just now
            val job = JobInfo.Builder(ID, ComponentName(context, AlarmJob::class.java))
                .setPersisted(true)
                .setBackoffCriteria(PAUSE_MS, JobInfo.BACKOFF_POLICY_LINEAR)
            // any network, as in AndroidNetworkMonitor: the simple form waits until Android has found it working
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                job.setRequiredNetwork(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build(),
                )
            } else {
                job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            }
            // expedited: at once, also while the phone sleeps or saves battery; refused when the app used up its share
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (scheduler.schedule(job.setExpedited(true).build()) == JobScheduler.RESULT_SUCCESS) return
                job.setExpedited(false)
            }
            scheduler.schedule(job.build())
        }

        fun cancel(context: Context) {
            context.getSystemService<JobScheduler>()?.cancel(ID)
        }
    }
}
