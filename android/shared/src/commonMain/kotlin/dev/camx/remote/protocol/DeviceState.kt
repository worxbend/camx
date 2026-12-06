package dev.camx.remote.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Body of GET /api/state and of every command response (firmware status.hpp). */
@Serializable
data class DeviceState(
    val firmware: String = "",
    val api: Int = 1,
    @SerialName("api_minor") val apiMinor: Int = 0,
    val result: String = "ok",
    val epoch: Long,
    val seq: Long,
    val armed: Boolean,
    val referenced: Boolean,
    val stopped: Boolean,
    val moving: Boolean,
    val jogging: Boolean = false,
    val queued: Boolean = false,
    val fault: String = "ok",
    val commissioned: Boolean = false,
    @SerialName("storage_ok") val storageOk: Boolean = true,
    @SerialName("settings_dirty") val settingsDirty: Boolean = false,
    val eta: Double = 0.0,
    val motion: MotionScales = MotionScales(),
    val axes: List<Axis>,
    @SerialName("last_pose") val lastPose: Pose = Pose(),
    val presets: List<Preset> = emptyList(),
) {
    val pan: Axis get() = axes[0]
    val tilt: Axis get() = axes[1]
    val hasFault: Boolean get() = fault != "ok"
}

@Serializable
data class Axis(
    val degrees: Double,
    val target: Double = degrees,
    val minimum: Double,
    val maximum: Double,
    /** Stored top speed in deg/s; jog and moves run at this times the motion scale. */
    val speed: Double = 0.0,
)

@Serializable
data class MotionScales(val speed: Double = 1.0, val accel: Double = 1.0, val jerk: Double = 1.0)

@Serializable
data class Pose(val valid: Boolean = false, val pan: Double = 0.0, val tilt: Double = 0.0)

@Serializable
data class Preset(val valid: Boolean = false, val pan: Double = 0.0, val tilt: Double = 0.0, val name: String = "")

internal val stateJson = Json { ignoreUnknownKeys = true }

/** Parses a state body; null when it is not a full state object (e.g. a bare 400/401 body). */
fun parseDeviceState(body: String): DeviceState? =
    runCatching { stateJson.decodeFromString(DeviceState.serializer(), body) }
        .getOrNull()
        ?.takeIf { it.axes.size == 2 }
