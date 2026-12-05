package dev.camx.remote.client

import dev.camx.remote.protocol.DeviceState

/** Outcome of one HTTP exchange with the camera. */
sealed interface Reply {
    /** HTTP 200/400/409 with a full state body. [accepted] is true only for 200 + "ok". */
    data class State(val httpStatus: Int, val state: DeviceState) : Reply {
        val accepted: Boolean get() = httpStatus == 200 && state.result == "ok"
    }
    data object Unauthorized : Reply
    data object Timeout : Reply
    data class Failed(val reason: String) : Reply
}

/** One request at a time; implementations never retry. */
interface CamxTransport {
    suspend fun readState(): Reply
    suspend fun command(body: String): Reply
}
