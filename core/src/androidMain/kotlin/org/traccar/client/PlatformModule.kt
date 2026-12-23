package org.traccar.client

import android.content.Context
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android
import org.koin.core.module.Module
import org.koin.dsl.module
import org.traccar.client.db.Database

internal actual fun createProcessParts(inMemory: Boolean) = ProcessParts(
    database = AndroidSqliteDriver(Database.Schema, applicationContext, if (inMemory) null else "tracker.db").opened(),
    // the library's own limits are 100 s, which in weak signal hold up the next try
    httpClient = HttpClient(Android) {
        engine {
            connectTimeout = CONNECT_TIMEOUT_MS
            socketTimeout = ANSWER_TIMEOUT_MS
        }
    },
    network = AndroidNetworkMonitor(applicationContext),
)

private const val CONNECT_TIMEOUT_MS = 30_000

/** Longer than a server ever takes: what it got but could not confirm is sent again, and it has to pass that over. */
private const val ANSWER_TIMEOUT_MS = 45_000

internal actual fun platformModule(): Module = module {
    single<Context> { applicationContext }
    single<PositionProcessor> { AndroidBatteryProcessor(get()) }

    single<LocationSource> {
        val context = get<Context>()
        val config = get<Config>()
        val playServicesAvailable = GoogleApiAvailability.getInstance()
            .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        val useFused = !config.preferPlatformProviders && playServicesAvailable
        Log.log("Using ${if (useFused) "Fused" else "Android"}LocationSource")
        if (useFused) {
            FusedLocationSource(get(), get(), get(), get())
        } else {
            AndroidLocationSource(get(), get(), get(), get())
        }
    }

    single { ActivityRecognitionDetector(get(), get(), get(), get()) }
    single { GeofenceDetector(get(), get(), get(), get(), get()) }
    single { WakeLockHolder(get(), get(), get(), get()) }
    single { AlarmHeartbeatTrigger(get(), get(), get(), get()) }
    single { ForegroundServiceHolder(get(), get(), get()) }
    single { AlarmListener { TrackerService.alarmEnded(get(), it) } }

    single<List<SignalSource>> {
        val config = get<Config>()
        buildList {
            if (config.location.stopDetection) {
                add(get<ActivityRecognitionDetector>())
                add(get<GeofenceDetector>())
                if (config.location.heartbeatIntervalSeconds > 0) {
                    add(get<AlarmHeartbeatTrigger>())
                }
            }
            add(get<WakeLockHolder>())
            add(get<ForegroundServiceHolder>())
        }
    }
}
