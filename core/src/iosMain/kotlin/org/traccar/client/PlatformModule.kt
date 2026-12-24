package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import app.cash.sqldelight.driver.native.inMemoryDriver
import co.touchlab.sqliter.DatabaseFileContext
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.cinterop.ExperimentalForeignApi
import org.koin.core.module.Module
import org.koin.dsl.module
import org.traccar.client.db.Database
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey

private const val DATABASE_NAME = "tracker.db"

internal actual fun createProcessParts(inMemory: Boolean) = ProcessParts(
    database = if (inMemory) inMemoryDriver(Database.Schema).opened() else phoneDatabase(),
    httpClient = HttpClient(Darwin),
    network = IosNetworkMonitor(),
)

/**
 * Not part of a backup: a new phone set up from one would track and send with this phone's device ID, and go on with a
 * run or an alarm of the old one.
 */
@OptIn(ExperimentalForeignApi::class)
private fun phoneDatabase(): SqlDriver = NativeSqliteDriver(Database.Schema, DATABASE_NAME).opened().also {
    val path = DatabaseFileContext.databasePath(DATABASE_NAME, null)
    for (suffix in listOf("", "-wal", "-shm")) {
        NSURL.fileURLWithPath(path + suffix).setResourceValue(true, NSURLIsExcludedFromBackupKey, null)
    }
}

internal actual fun platformModule(): Module = module {
    single<PositionProcessor> { IosBatteryProcessor() }

    single { IosBatteryProfiles(get(), get<GivenConfig>().config, get()) }
    single { IosLocationSource(get(), get(), get(), get()) }
    single<LocationSource> { get<IosLocationSource>() }

    single { MotionActivityDetector(get(), get(), get()) }
    single { RegionDetector(get(), get(), get(), get(), get()) }
    single { IosBackgroundHeartbeat(get(), get(), get(), get(), get()) }
    single<AlarmListener> { IosNotices(get(), get(), get()) }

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
