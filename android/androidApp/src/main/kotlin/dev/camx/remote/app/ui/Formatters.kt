package dev.camx.remote.app.ui

import java.util.Locale

internal const val UNKNOWN_READOUT = "—"
private const val UNICODE_MINUS = '\u2212'

/**
 * Formats an angle in degrees using [Locale.US], explicit sign, Unicode minus,
 * and normalized zero (never emits "−0.0°" or "NaN°").
 */
fun formatDegrees(value: Double, decimals: Int = 1): String {
    require(decimals >= 0) { "decimals must be non-negative" }
    if (!value.isFinite()) return UNKNOWN_READOUT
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
    if (!value.isFinite()) return "0.00"
    val normalized = if (value == 0.0) 0.0 else value
    val formatted = String.format(Locale.US, "%.2f", normalized)
    return if (isFormattedNegativeZero(formatted)) formatted.substring(1) else formatted
}

/** Formats a remaining motion ETA in seconds using [Locale.US]. */
fun formatEtaSeconds(seconds: Double): String {
    val clamped = if (seconds.isFinite() && seconds > 0.0) seconds else 0.0
    return String.format(Locale.US, "%.1f", clamped)
}

/** Formats an angular speed in degrees per second using [Locale.US], guarding non-finite inputs. */
fun formatDegPerSecond(value: Double): String {
    if (!value.isFinite()) return UNKNOWN_READOUT
    val normalized = if (value == 0.0) 0.0 else value
    val formatted = String.format(Locale.US, "%.1f\u00b0/s", normalized)
    return if (isFormattedNegativeZero(formatted)) formatted.substring(1) else formatted
}

/**
 * Parses a user-entered decimal angle accepting '.' or ',' as decimal separator,
 * returning null if malformed, non-finite, or outside [min]..[max].
 */
fun parseAngleInRange(input: String, min: Double, max: Double): Double? {
    if (!min.isFinite() || !max.isFinite() || min > max) return null
    val parsed = input.trim().replace(',', '.').toDoubleOrNull() ?: return null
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
