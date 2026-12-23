package org.traccar.client

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.koin.core.module.Module
import org.koin.dsl.module

internal fun coreModule(parts: ProcessParts): Module = module {
    single { parts }
    single { parts.database }
    single { parts.httpClient }
    single { parts.network }
    single { ConfigStore(get()) }
    single<PositionQueue> { parts.queue }
    single<Flow<Position>> { get<LocationSource>().positions }
    single<StateFlow<State>> { get<StateStore>().state }
    single { ComponentCoroutineScope() }

    single { HttpUploader(get(), get()) }
    single<Uploader> { get<HttpUploader>() }
    single { LocationFilter(get(), get()) }

    single {
        TrackerEngine(
            stateStore = get(),
            queue = get(),
            network = get(),
            locationSource = get(),
            signalSources = get(),
            processors = listOf(get<LocationFilter>(), get()),
            uploader = get(),
            buffer = get<Config>().buffer,
            batchSize = get<Config>().batchSize,
            scope = get<ComponentCoroutineScope>(),
            restRadiusMeters = get<Config>().location.stationaryRadiusMeters,
            // the heartbeat trigger exists only with stop detection (PlatformModule), and #26 needs stop detection
            activeHeartbeat = get<Config>().location.let { if (it.stopDetection) it.heartbeatIntervalSeconds.seconds else Duration.ZERO },
        )
    }

    single { AlarmSender(get(), get(), get(), get<HttpUploader>()::send, get(), get(), get<ComponentCoroutineScope>()) }

    single {
        Tracker(
            config = get<GivenConfig>().config,
            stateStore = get(),
            locationSource = get(),
            batteryProcessor = get(),
            uploader = get(),
            queue = get(),
            componentScope = get(),
        )
    }
}

internal expect fun platformModule(): Module
