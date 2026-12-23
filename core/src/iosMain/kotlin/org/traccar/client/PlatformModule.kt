package org.traccar.client

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import app.cash.sqldelight.driver.native.inMemoryDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import org.koin.core.module.Module
import org.koin.dsl.module
import org.traccar.client.db.Database

internal actual fun createProcessParts(inMemory: Boolean) = ProcessParts(
    database = (if (inMemory) inMemoryDriver(Database.Schema) else NativeSqliteDriver(Database.Schema, "tracker.db")).opened(),
    httpClient = HttpClient(Darwin),
    network = IosNetworkMonitor(),
)

internal actual fun platformModule(): Module = module {
    single<PositionProcessor> { IosBatteryProcessor() }

    single { IosBatteryProfiles(get(), get<GivenConfig>().config, get()) }
    single<LocationSource> { IosLocationSource(get(), get(), get(), get()) }

    single { MotionActivityDetector(get(), get(), get()) }
    single { RegionDetector(get(), get(), get(), get(), get()) }
    single { IosBackgroundHeartbeat(get(), get(), get(), get()) }
    single { AlarmListener { } } // an iPhone says it only in the app

    single<List<SignalSource>> {
        val config = get<Config>()
        buildList {
            if (config.location.stopDetection) {
                add(get<MotionActivityDetector>())
                add(get<RegionDetector>())
                if (config.location.heartbeatIntervalSeconds > 0) {
                    add(get<IosBackgroundHeartbeat>())
                }
            }
        }
    }
}
