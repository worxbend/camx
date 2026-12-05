package dev.camx.remote.session

/** Friendly text for a firmware `result` or `fault` value. */
fun friendlyResult(result: String): String = when (result) {
    "busy" -> "Camera is busy. Wait for the motion to finish."
    "not_armed" -> "Arm the motors first."
    "not_referenced" -> "Set the reference first."
    "stopped" -> "STOP is latched. Disarm, then set the reference again."
    "stale" -> "Another controller used this camera. Session refreshed; arm again to move."
    "range" -> "That is outside the camera's limits."
    "invalid" -> "The camera rejected this request."
    "storage" -> "The camera could not save to its storage."
    "timing_fault" -> "Motor timing fault. Disarm and set the reference again."
    else -> "Camera answered \"$result\"."
}

const val MSG_UNAUTHORIZED = "Wrong API token. Enter the token for this camera."
const val MSG_OFFLINE = "Can't reach the camera. Check that the phone is on the same Wi-Fi."
const val MSG_NOT_OWNED = "Arm the motors from this phone to move."
const val MSG_STOP_UNCONFIRMED = "STOP was not confirmed. Press STOP again or cut power."
const val MSG_SEQ_EXHAUSTED = "Session counter is exhausted. Press STOP to start a new session."

fun msgTimeout(op: String) = "No reply in 2 s. \"$op\" was not retried; reading the camera state."
