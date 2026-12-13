package dev.camx.remote.app.ui

import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val UNKNOWN_READOUT = "—"
internal const val UNICODE_MINUS = '\u2212'

// Cap finite LAN magnitudes so malformed telemetry cannot expand into hundreds of digits on screen.
internal const val MAX_DISPLAY_DEGREES = 10_000.0
internal const val MAX_DISPLAY_SPEED_DEG_PER_S = 10_000.0
internal const val MAX_DISPLAY_ETA_SECONDS = 9_999.9

/**
 * Formats an angle in degrees using [Locale.US], explicit sign, Unicode minus,
 * and normalized zero (never emits "−0.0°" or "NaN°").
 */
fun formatDegrees(value: Double, decimals: Int = 1): String {
    require(decimals >= 0) { "decimals must be non-negative" }
    if (!value.isFinite() || abs(value) > MAX_DISPLAY_DEGREES) return UNKNOWN_READOUT
    val normalized = if (value == 0.0) 0.0 else value
    val formatted = String.format(Locale.US, "%+.${decimals}f°", normalized)
    val zeroNormalized = if (isFormattedNegativeZero(formatted)) {
        '+' + formatted.substring(1)
    } else {
        formatted
    }
    return zeroNormalized.replace('-', UNICODE_MINUS)
}

/** Formats an angle for editable numeric text fields with [Locale.US] decimal separator. */
fun formatAngleInput(value: Double): String {
    if (!value.isFinite() || abs(value) > MAX_DISPLAY_DEGREES) return "0.00"
    val normalized = if (value == 0.0) 0.0 else value
    val formatted = String.format(Locale.US, "%.2f", normalized)
    return if (isFormattedNegativeZero(formatted)) formatted.substring(1) else formatted
}

/** Formats a remaining motion ETA in seconds using [Locale.US]. */
fun formatEtaSeconds(seconds: Double): String {
    val clamped = if (seconds.isFinite() && seconds > 0.0) {
        seconds.coerceAtMost(MAX_DISPLAY_ETA_SECONDS)
    } else {
        0.0
    }
    return String.format(Locale.US, "%.1f", clamped)
}

/** Formats an angular speed in degrees per second using [Locale.US], guarding non-finite inputs. */
fun formatDegPerSecond(value: Double): String {
    if (!value.isFinite() || abs(value) > MAX_DISPLAY_SPEED_DEG_PER_S) return UNKNOWN_READOUT
    val normalized = if (value == 0.0) 0.0 else value
    val formatted = String.format(Locale.US, "%.1f\u00b0/s", normalized)
    return if (isFormattedNegativeZero(formatted)) formatted.substring(1) else formatted
}

/** Converts a motion speed scale (clamped to the protocol range) to a whole percentage. */
internal fun speedScalePercent(scale: Double): Int {
    val clamped = if (scale.isFinite()) scale.coerceIn(SPEED_SCALE_MIN, SPEED_SCALE_MAX) else SPEED_SCALE_MAX
    return (clamped * 100.0).roundToInt()
}

/** Formats a motion speed scale (clamped to the protocol range) as a whole percentage. */
internal fun formatSpeedPercent(scale: Double): String {
    if (!scale.isFinite()) return UNKNOWN_READOUT
    return "${speedScalePercent(scale)} %"
}

/** Formats the full-deflection pan/tilt speed summary, or null when axis speeds are unavailable. */
internal fun formatFullPadSpeedSummary(
    panMaxSpeed: Double,
    tiltMaxSpeed: Double,
    scale: Double,
): String? {
    if (!panMaxSpeed.isFinite() || !tiltMaxSpeed.isFinite() || !scale.isFinite()) return null
    if (panMaxSpeed <= 0.0 || tiltMaxSpeed <= 0.0) return null
    if (panMaxSpeed > MAX_DISPLAY_SPEED_DEG_PER_S || tiltMaxSpeed > MAX_DISPLAY_SPEED_DEG_PER_S) return null
    val clamped = scale.coerceIn(SPEED_SCALE_MIN, SPEED_SCALE_MAX)
    return "Full pad: pan ${formatDegPerSecond(panMaxSpeed * clamped)} · tilt ${formatDegPerSecond(tiltMaxSpeed * clamped)}"
}

/**
 * Parses a user-entered decimal angle accepting '.' or ',' as decimal separator
 * and ASCII or Unicode minus, returning null if malformed, non-finite, or outside [min]..[max].
 */
fun parseAngleInRange(input: String, min: Double, max: Double): Double? {
    if (!min.isFinite() || !max.isFinite() || min > max) return null
    val parsed = input.trim().replace(UNICODE_MINUS, '-').replace(',', '.').toDoubleOrNull() ?: return null
    return parsed.takeIf { it.isFinite() && it in min..max }
}

private fun isFormattedNegativeZero(formatted: String): Boolean {
    if (!formatted.startsWith('-')) return false
    var hasDigit = false
    for (index in 1 until formatted.length) {
        when (val ch = formatted[index]) {
            '0' -> hasDigit = true
            '.', '°', '/', 's' -> Unit
            else -> return false
        }
    }
    return hasDigit
}
