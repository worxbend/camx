package dev.camx.remote.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal const val MAX_WIRE_TEXT_LENGTH = 64

internal fun String.isBoundedPrintableAscii(maxLength: Int = MAX_WIRE_TEXT_LENGTH): Boolean =
    length <= maxLength && all { it in ' '..'~' }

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
    init {
        require(apiMinor >= 0) { "apiMinor must be non-negative" }
        require(firmware.isBoundedPrintableAscii()) {
            "firmware must be printable ASCII up to $MAX_WIRE_TEXT_LENGTH chars"
        }
        require(result.isNotEmpty() && result.isBoundedPrintableAscii()) {
            "result must be non-empty printable ASCII up to $MAX_WIRE_TEXT_LENGTH chars"
        }
        require(fault.isNotEmpty() && fault.isBoundedPrintableAscii()) {
            "fault must be non-empty printable ASCII up to $MAX_WIRE_TEXT_LENGTH chars"
        }
        require(axes.size == 2) { "device state must contain 2 axes" }
        require(epoch in 0L..MAX_SEQ) { "epoch out of range" }
        require(seq in 0L..MAX_SEQ) { "seq out of range" }
        require(eta.isFinite() && eta >= 0.0) { "eta must be finite and non-negative" }
        require(presets.size <= PRESET_SLOTS) { "presets exceed $PRESET_SLOTS slots" }
    }

    val pan: Axis get() = axes[0]
    val tilt: Axis get() = axes[1]
    val resultCode: FirmwareCode get() = FirmwareCode.fromWire(result)
    val faultCode: FirmwareCode get() = FirmwareCode.fromWire(fault)
    val hasFault: Boolean get() = faultCode != FirmwareCode.Ok
    val isTimingFault: Boolean get() = faultCode == FirmwareCode.TimingFault
    val supportsV11: Boolean get() = apiMinor >= 1
}

@Serializable
data class Axis(
    val degrees: Double,
    val target: Double = degrees,
    val minimum: Double,
    val maximum: Double,
    /** Stored top speed in deg/s; jog and moves run at this times the motion scale. */
    val speed: Double = 0.0,
) {
    init {
        require(degrees.isFinite()) { "axis degrees must be finite" }
        require(target.isFinite()) { "axis target must be finite" }
        require(minimum.isFinite() && maximum.isFinite() && minimum < maximum && (maximum - minimum).isFinite()) {
            "axis limits must be finite with minimum < maximum and finite span"
        }
        require(speed.isFinite() && speed >= 0.0) { "axis speed must be finite and non-negative" }
    }
}

@Serializable
data class MotionScales(val speed: Double = 1.0, val accel: Double = 1.0, val jerk: Double = 1.0) {
    init {
        require(speed.isFinite() && speed > 0.0) { "motion speed scale must be finite and positive" }
        require(accel.isFinite() && accel > 0.0) { "motion accel scale must be finite and positive" }
        require(jerk.isFinite() && jerk > 0.0) { "motion jerk scale must be finite and positive" }
    }
}

@Serializable
data class Pose(val valid: Boolean = false, val pan: Double = 0.0, val tilt: Double = 0.0) {
    init {
        require(pan.isFinite() && tilt.isFinite()) { "pose angles must be finite" }
    }
}

@Serializable
data class Preset(val valid: Boolean = false, val pan: Double = 0.0, val tilt: Double = 0.0, val name: String = "") {
    init {
        require(pan.isFinite() && tilt.isFinite()) { "preset angles must be finite" }
        require(name.isBoundedPrintableAscii()) {
            "preset name must be printable ASCII up to $MAX_WIRE_TEXT_LENGTH chars"
        }
    }
}

internal val stateJson = Json { ignoreUnknownKeys = true }

/** Parses a state body; null when it is not a full API v1 state object (e.g. a bare 400/401 body). */
fun parseDeviceState(body: String): DeviceState? = try {
    stateJson.decodeFromString(DeviceState.serializer(), body)
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}?.takeIf { it.api == 1 }
