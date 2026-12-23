package org.traccar.client

interface Uploader {
    suspend fun upload(position: Position): Boolean

    /** Sends [positions] (oldest first) in one request where it can. -> how many from the front the server took. */
    suspend fun upload(positions: List<Position>): Int {
        for ((i, p) in positions.withIndex()) if (!upload(p)) return i
        return positions.size
    }
}

/** What became of one request. */
internal enum class UploadAnswer {
    TAKEN,

    /** The server will not take it, now or later (a 4xx). */
    REFUSED,

    /** The server could not take it now (a 5xx, or too many requests). */
    BUSY,

    /** No answer: no network, or none in time. */
    NONE;

    companion object {
        fun of(status: Int): UploadAnswer = when (status) {
            in 200..299 -> TAKEN
            408, 429 -> BUSY
            in 400..499 -> REFUSED
            else -> BUSY
        }
    }
}

/**
 * The server's answer that this device's tracking has ended (HTTP 410, as a server answers positions of an event that is
 * over): the engine stops tracking and drops the positions still waiting, which the server would not take.
 */
class TrackingEndedException : Exception("The server says tracking has ended")
