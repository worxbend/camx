package dev.camx.remote.protocol

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Normalized jog speeds; each component is 0 or 0.025..1 in magnitude (firmware rule). */
data class JogVector(val pan: Double, val tilt: Double) {
    val isZero: Boolean get() = pan == 0.0 && tilt == 0.0

    fun distanceTo(other: JogVector): Double = maxOf(abs(pan - other.pan), abs(tilt - other.tilt))

    companion object {
        val Zero = JogVector(0.0, 0.0)
    }
}

/**
 * Maps a pad position (x right, y up, unit disk) to a jog vector: radial dead zone,
 * rescale to full range, then per-axis 0.05 steps so tiny values snap to 0.
 */
fun shapeJog(x: Double, y: Double, deadZone: Double = 0.15): JogVector {
    val radius = hypot(x, y)
    if (radius <= deadZone) return JogVector.Zero
    val clamped = minOf(radius, 1.0)
    val scale = (clamped - deadZone) / (1.0 - deadZone) / radius
    return JogVector(step(x * scale), step(y * scale))
}

private fun step(value: Double): Double {
    val snapped = (value.coerceIn(-1.0, 1.0) * 20).roundToInt() / 20.0
    return if (abs(snapped) < 0.025) 0.0 else snapped
}
