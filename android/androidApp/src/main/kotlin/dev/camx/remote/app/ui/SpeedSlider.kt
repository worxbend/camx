package dev.camx.remote.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.camx.remote.client.REQUEST_TIMEOUT_MS
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.protocol.SPEED_SCALE_STEP
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val SPEED_RANGE = SPEED_SCALE_MIN.toFloat()..SPEED_SCALE_MAX.toFloat()
private val SPEED_STEPS_PER_UNIT = (1.0 / SPEED_SCALE_STEP).roundToInt()
private val SPEED_SLIDER_STEPS =
    (((SPEED_SCALE_MAX - SPEED_SCALE_MIN) / SPEED_SCALE_STEP).roundToInt() - 1).coerceAtLeast(0)

internal sealed interface SpeedOverride {
    data object None : SpeedOverride
    data class Dragging(val value: Float) : SpeedOverride
    data class Pending(val scale: Double, val requestId: Long) : SpeedOverride
}

private class RequestIdCounter(var next: Long = 1L)

@Composable
internal fun SpeedSlider(
    state: SpeedControlState,
    onSpeedChange: (Double) -> Unit,
) {
    val enabled = state.canAdjustSpeed
    val requestCounter = remember { RequestIdCounter() }
    // Keying resets any in-flight drag or optimistic target when the link drops or device state updates.
    var override by remember(enabled, state.speedScale) { mutableStateOf<SpeedOverride>(SpeedOverride.None) }

    val activePending = override as? SpeedOverride.Pending
    if (activePending != null) {
        LaunchedEffect(activePending) {
            delay(REQUEST_TIMEOUT_MS)
            if (override == activePending) {
                override = SpeedOverride.None
            }
        }
    }

    val activeScale = resolveDisplayedSpeedScale(state.speedScale, override)
    val isOverridden = override != SpeedOverride.None
    val percent = speedScalePercent(activeScale)
    val percentLabel = if (isOverridden) formatSpeedPercent(activeScale) else state.speedPercentLabel
    val speedSummary = if (isOverridden) {
        formatFullPadSpeedSummary(state.panMaxSpeed, state.tiltMaxSpeed, activeScale)
    } else {
        state.fullPadSpeedSummary
    }

    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Speed", style = MaterialTheme.typography.titleSmall)
            Text(
                text = percentLabel,
                style = NumericTitleSmallStyle,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (speedSummary != null) {
            Text(
                text = speedSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = activeScale.toFloat().coerceIn(SPEED_RANGE),
            onValueChange = { if (enabled) override = SpeedOverride.Dragging(it) },
            onValueChangeFinished = {
                val nextOverride = commitSpeedOverride(
                    current = override,
                    deviceSpeedScale = state.speedScale,
                    enabled = enabled,
                    nextRequestId = requestCounter.next,
                )
                override = nextOverride
                if (nextOverride is SpeedOverride.Pending) {
                    requestCounter.next = nextOverride.requestId + 1L
                    onSpeedChange(nextOverride.scale)
                }
            },
            valueRange = SPEED_RANGE,
            steps = SPEED_SLIDER_STEPS,
            enabled = enabled,
            modifier = Modifier.semantics {
                contentDescription = "Motion speed"
                stateDescription = "$percent percent"
            },
        )
    }
}

internal fun resolveDisplayedSpeedScale(
    deviceSpeedScale: Double,
    override: SpeedOverride,
): Double {
    val raw = when (override) {
        SpeedOverride.None -> deviceSpeedScale
        is SpeedOverride.Dragging -> override.value.toDouble()
        is SpeedOverride.Pending -> override.scale
    }
    return if (raw.isFinite()) raw.coerceIn(SPEED_SCALE_MIN, SPEED_SCALE_MAX) else SPEED_SCALE_MAX
}

internal fun commitSpeedOverride(
    current: SpeedOverride,
    deviceSpeedScale: Double,
    enabled: Boolean,
    nextRequestId: Long,
): SpeedOverride {
    if (!enabled || current !is SpeedOverride.Dragging) return SpeedOverride.None
    val snapped = snapSpeedScale(current.value)
    val currentSnapped = snapSpeedScale(deviceSpeedScale.toFloat())
    return if (snapped != currentSnapped) {
        SpeedOverride.Pending(scale = snapped, requestId = nextRequestId)
    } else {
        SpeedOverride.None
    }
}

internal fun snapSpeedScale(raw: Float): Double {
    if (!raw.isFinite()) return SPEED_SCALE_MAX
    val quantized = (raw.toDouble() * SPEED_STEPS_PER_UNIT).roundToInt().toDouble() / SPEED_STEPS_PER_UNIT
    return quantized.coerceIn(SPEED_SCALE_MIN, SPEED_SCALE_MAX)
}
