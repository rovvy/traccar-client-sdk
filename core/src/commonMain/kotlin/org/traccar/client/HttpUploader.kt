package org.traccar.client

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Instant
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.round
import kotlin.time.TimeSource

class HttpUploader(
    private val config: Config,
    private val httpClient: HttpClient,
) : Uploader {

    override suspend fun upload(position: Position): Boolean = send(position, config.deviceId) == UploadAnswer.TAKEN

    /** One position, sent as [deviceId]'s. */
    internal suspend fun send(position: Position, deviceId: String): UploadAnswer = request {
        httpClient.submitForm(
            url = config.serverUrl,
            formParameters = Parameters.build {
                append("id", deviceId)
                position.latitude?.let { append("lat", it.toString()) }
                position.longitude?.let { append("lon", it.toString()) }
                append("timestamp", (position.time / 1000).toString())
                position.accuracy?.let { append("accuracy", it.toString()) }
                position.altitude?.let { append("altitude", it.toString()) }
                position.speed?.let { append("speed", it.toKnots().toString()) }
                position.bearing?.let { append("bearing", it.toString()) }
                position.battery?.let { append("batt", it.toString()) }
                position.charging?.let { append("charge", it.toString()) }
                position.alarm?.let { append("alarm", it) }
                position.fixTime?.let { append("fix_timestamp", (it / 1000).toString()) }
            },
        ) {
            appendHeaders()
        }
    }

    /**
     * Several positions (the engine gives at most `Config.batchSize`) in one JSON request: `{"device_id", "location":
     * [...]}`, each in the Traccar Client JSON form (ISO time, coords in degrees, speed in m/s, battery level 0-1).
     * All or none: the answer is for the whole request. One position goes as form fields, as without batching.
     * Buffered positions carry no alarm (the queue does not keep one; an SOS is sent on its own, never queued).
     */
    override suspend fun upload(positions: List<Position>): Int {
        if (positions.isEmpty()) return 0
        if (positions.size == 1) return if (upload(positions[0])) 1 else 0
        Log.log("Upload batch of ${positions.size}")
        val body = buildJsonObject {
            put("device_id", config.deviceId)
            put("location", buildJsonArray { positions.forEach { add(it.toJson()) } })
        }
        val answer = request {
            httpClient.post(config.serverUrl) {
                appendHeaders()
                setBody(TextContent(body.toString(), ContentType.Application.Json))
            }
        }
        return if (answer == UploadAnswer.TAKEN) positions.size else 0
    }

    /**
     * The app's headers, and `X-Tracking-Stop: 410`: this client stops tracking when the server answers 410 (a server
     * that knows the header answers positions of an event that is over with it; any other client keeps getting 200).
     */
    private fun HttpRequestBuilder.appendHeaders() {
        config.headers.forEach { (name, value) -> headers.append(name, value) }
        headers.append("X-Tracking-Stop", "410")
    }

    /**
     * One request: the log line `Upload response NNN in N ms` (apps read the code after "Upload response "; the time
     * on the monotonic clock, so a change of the phone's clock does not show in it) and the status.
     * Throws [TrackingEndedException] on 410.
     */
    private suspend fun request(request: suspend () -> HttpResponse): UploadAnswer {
        val started = TimeSource.Monotonic.markNow()
        val code = try {
            val response = request()
            Log.log("Upload response ${response.status.value} in ${started.elapsedNow().inWholeMilliseconds} ms")
            val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
            val ok = response.status.isSuccess()
            updateStatus {
                it.copy(
                    lastUploadTime = now,
                    lastUploadCode = response.status.value,
                    lastSentTime = if (ok) now else it.lastSentTime,
                    noAnswerSince = null,
                )
            }
            response.status
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.log("Upload error after ${started.elapsedNow().inWholeMilliseconds} ms: ${e.message}")
            val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
            updateStatus { it.copy(lastUploadTime = now, lastUploadCode = 0, noAnswerSince = it.noAnswerSince ?: now) }
            return UploadAnswer.NONE
        }
        if (code == HttpStatusCode.Gone) throw TrackingEndedException()
        return UploadAnswer.of(code.value)
    }

    // A value that is not a finite number is left out: JSON has no NaN, and one would make the whole batch unreadable
    // (the server would answer saved 0 and the positions would be gone).
    private fun Position.toJson(): JsonObject = buildJsonObject {
        put("timestamp", Instant.fromEpochMilliseconds(time).toString())
        putJsonObject("coords") {
            fun num(key: String, value: Double?) { if (value != null && value.isFinite()) put(key, value) }
            num("latitude", latitude)
            num("longitude", longitude)
            num("accuracy", accuracy)
            num("speed", speed)
            num("heading", bearing)
            num("altitude", altitude)
        }
        if (battery != null || charging != null) {
            putJsonObject("battery") {
                battery?.let { put("level", it / 100.0) }
                charging?.let { put("is_charging", it) }
            }
        }
    }

    private fun Double.toKnots(): Double = round(this * 1.94384 * 100) / 100
}
