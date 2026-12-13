package dev.camx.remote.session

import dev.camx.remote.client.FailureKind
import dev.camx.remote.client.REQUEST_TIMEOUT_MS
import dev.camx.remote.protocol.FirmwareCode

/** Friendly text for a firmware `result` or `fault` value. */
fun friendlyResult(result: String): String = friendlyResult(FirmwareCode.fromWire(result))

/** Friendly text for a typed firmware [code]. */
fun friendlyResult(code: FirmwareCode): String = when (code) {
    FirmwareCode.Busy -> "Camera is busy. Wait for the motion to finish."
    FirmwareCode.NotArmed -> "Arm the motors first."
    FirmwareCode.NotReferenced -> "Set the reference first."
    FirmwareCode.Stopped -> "STOP is latched. Disarm, then set the reference again."
    FirmwareCode.Stale -> "Another controller used this camera. Session refreshed; arm again to move."
    FirmwareCode.Range -> "That is outside the camera's limits."
    FirmwareCode.Invalid -> "The camera rejected this request."
    FirmwareCode.Storage -> "The camera could not save to its storage."
    FirmwareCode.TimingFault -> "Motor timing fault. Disarm and set the reference again."
    FirmwareCode.Ok, is FirmwareCode.Unknown -> "Camera answered \"${code.wireValue}\"."
}

const val MSG_UNAUTHORIZED = "Wrong API token. Enter the token for this camera."
const val MSG_OFFLINE = "Can't reach the camera. Check that the phone is on the same Wi-Fi."
const val MSG_NOT_OWNED = "Arm the motors from this phone to move."
const val MSG_STOP_UNCONFIRMED = "STOP was not confirmed. Press STOP again or cut power."
const val MSG_SEQ_EXHAUSTED = "Session counter is exhausted. Press STOP to start a new session."
const val MSG_UNEXPECTED_REPLY = "Unexpected reply from camera. Check the address and firmware version."
const val MSG_INVALID_ADDRESS = "Invalid camera address. Check the host and port."

private val REQUEST_TIMEOUT_LABEL: String =
    if (REQUEST_TIMEOUT_MS % 1_000L == 0L) {
        "${REQUEST_TIMEOUT_MS / 1_000L} s"
    } else {
        "$REQUEST_TIMEOUT_MS ms"
    }

fun msgTimeout(op: String) =
    "No reply in $REQUEST_TIMEOUT_LABEL. \"$op\" was not retried; reading the camera state."

fun msgCommandFailed(op: String) =
    "Could not confirm \"$op\". It was not retried; reading the camera state."

fun msgRefreshFailed(kind: FailureKind): String = when (kind) {
    FailureKind.InvalidPayload, FailureKind.UnexpectedStatus -> MSG_UNEXPECTED_REPLY
    FailureKind.InvalidRequest -> MSG_INVALID_ADDRESS
    FailureKind.Network, FailureKind.Unknown -> MSG_OFFLINE
}
