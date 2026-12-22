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

internal actual fun createProcessParts() = ProcessParts(
    database = AndroidSqliteDriver(Database.Schema, applicationContext, "tracker.db"),
    // the library's own limit is 100 s, which in weak signal holds up the next try; only connecting is limited, as a
    // request given up later may have reached the server and would be sent twice
    httpClient = HttpClient(Android) { engine { connectTimeout = CONNECT_TIMEOUT_MS } },
    network = AndroidNetworkMonitor(applicationContext),
)

private const val CONNECT_TIMEOUT_MS = 30_000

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
    single { WakeLockHolder(get(), get(), get()) }
    single { AlarmHeartbeatTrigger(get(), get(), get(), get()) }
    single { ForegroundServiceHolder(get(), get(), get()) }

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
            if (config.wakeLock) {
                add(get<WakeLockHolder>())
            }
            add(get<ForegroundServiceHolder>())
        }
    }
}

// the geofence and activity recognition run in Google Play services, also with the app asleep
internal actual val heartbeatLeavesRest: Boolean = false
