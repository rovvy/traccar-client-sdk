package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.flow.emptyFlow

/** A tracker on [driver]'s database with no phone behind it: its only fix is [cached], and [upload] takes the positions. */
internal suspend fun testTracker(
    driver: SqlDriver,
    deviceId: String = "test",
    states: StateStore? = null,
    cached: Position? = null,
    upload: (Position) -> Boolean = { false },
): Tracker = Tracker(
    config = Config(serverUrl = "https://example.org", deviceId = deviceId),
    stateStore = states ?: StateStore.create(driver),
    locationSource = object : LocationSource {
        override val positions = emptyFlow<Position>()
        override suspend fun fetchOnce() = cached
    },
    batteryProcessor = { it },
    uploader = object : Uploader {
        override suspend fun upload(position: Position) = upload(position)
    },
    queue = DatabaseQueue(driver),
    componentScope = ComponentCoroutineScope(),
)
