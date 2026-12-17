package dev.camx.remote.app.ui

import android.content.res.Configuration
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.camx.remote.protocol.JOG_DEFAULT_DEAD_ZONE
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.shapeJog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.hypot

private const val NUDGE = 0.3
private const val KNOB_TRAVEL_RATIO = 0.72f
private const val KNOB_RADIUS_RATIO = 0.24f
private val KnobSpring = spring<Offset>(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)
private val CardinalDirections = listOf(
    Offset(0f, -1f),
    Offset(0f, 1f),
    Offset(-1f, 0f),
    Offset(1f, 0f),
)

@Stable
private class JogKnobState(private val animationScope: CoroutineScope) {
    private val _offset = mutableStateOf(Offset.Zero)
    private var springJob: Job? = null

    val offset: Offset get() = _offset.value

    fun snapTo(unit: Offset) {
        springJob?.cancel()
        springJob = null
        _offset.value = unit
    }

    fun springBack() {
        val releaseOffset = _offset.value
        if (releaseOffset == Offset.Zero) return
        springJob?.cancel()
        springJob = animationScope.launch {
            animate(
                typeConverter = Offset.VectorConverter,
                initialValue = releaseOffset,
                targetValue = Offset.Zero,
                animationSpec = KnobSpring,
            ) { current, _ ->
                _offset.value = current
            }
        }
    }
}

/**
 * Normalizes a pointer [position] relative to [center] and [radius] into the unit disk,
 * returning [Offset.Zero] for degenerate radii or non-finite coordinates.
 */
internal fun normalizePadOffset(position: Offset, center: Offset, radius: Float): Offset {
    if (!radius.isFinite() || radius <= 0f) return Offset.Zero
    if (!position.x.isFinite() || !position.y.isFinite()) return Offset.Zero
    if (!center.x.isFinite() || !center.y.isFinite()) return Offset.Zero
    // Compute in Double so extreme finite Float coordinates cannot overflow before clamping.
    val dx = (position.x.toDouble() - center.x.toDouble()) / radius.toDouble()
    val dy = (position.y.toDouble() - center.y.toDouble()) / radius.toDouble()
    if (!dx.isFinite() || !dy.isFinite()) return Offset.Zero
    val length = hypot(dx, dy)
    if (!length.isFinite()) return Offset.Zero
    return if (length > 1.0) {
        Offset((dx / length).toFloat(), (dy / length).toFloat())
    } else {
        Offset(dx.toFloat(), dy.toFloat())
    }
}

/** Maps a unit-disk screen offset (y down) to a protocol [JogVector] (y up = +tilt). */
internal fun padOffsetToJogVector(unit: Offset): JogVector {
    if (!unit.x.isFinite() || !unit.y.isFinite()) return JogVector.Zero
    return shapeJog(unit.x.toDouble(), -unit.y.toDouble())
}

/**
 * Circular jog pad. Drag maps to a normalized pan/tilt vector (x right = +pan, up = +tilt)
 * with a dead zone; lifting or cancelling the drag sends zero. A haptic tick marks engagement.
 */
@Composable
fun JogPad(
    enabled: Boolean,
    disabledHint: String,
    onJog: (JogVector) -> Unit,
    onNudge: (JogVector) -> Unit,
    modifier: Modifier = Modifier,
    /** False when the caller draws [JogPadDisabledHint] itself, e.g. wider than a height-bound landscape pad. */
    showDisabledHint: Boolean = true,
) {
    val haptics = LocalHapticFeedback.current
    val onJogState = rememberUpdatedState(onJog)
    val animationScope = rememberCoroutineScope()
    val knobState = remember(animationScope) { JogKnobState(animationScope) }

    Box(
        modifier
            .aspectRatio(1f)
            .semantics(mergeDescendants = true) {
                contentDescription = "Jog pad"
                stateDescription = if (enabled) "Drag to move pan and tilt. Release to brake." else disabledHint
                if (enabled) {
                    customActions = listOf(
                        CustomAccessibilityAction("Nudge left") { onNudge(JogVector(-NUDGE, 0.0)); true },
                        CustomAccessibilityAction("Nudge right") { onNudge(JogVector(NUDGE, 0.0)); true },
                        CustomAccessibilityAction("Nudge up") { onNudge(JogVector(0.0, NUDGE)); true },
                        CustomAccessibilityAction("Nudge down") { onNudge(JogVector(0.0, -NUDGE)); true },
                    )
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled, knobState, haptics) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    trackJogGesture(knobState = knobState, haptics = haptics, onJogState = onJogState)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        JogPadCanvas(
            enabled = enabled,
            knobState = knobState,
            modifier = Modifier.fillMaxSize(),
        )
        if (showDisabledHint && !enabled && disabledHint.isNotEmpty()) {
            JogPadDisabledHint(
                hint = disabledHint,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

private suspend fun AwaitPointerEventScope.trackJogGesture(
    knobState: JogKnobState,
    haptics: HapticFeedback,
    onJogState: State<(JogVector) -> Unit>,
) {
    val down = awaitFirstDown()
    val radius = minOf(size.width, size.height) / 2f
    if (radius <= 0f) return
    val center = Offset(size.width / 2f, size.height / 2f)
    var engaged = false
    fun follow(position: Offset) {
        val unit = normalizePadOffset(position, center, radius)
        knobState.snapTo(unit)
        val vector = padOffsetToJogVector(unit)
        if (!vector.isZero && !engaged) {
            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        }
        engaged = !vector.isZero
        onJogState.value(vector)
    }
    try {
        down.consume()
        follow(down.position)
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            change.consume()
            follow(change.position)
        }
    } finally {
        // Lift, cancel, or disable: always brake immediately and spring the knob back.
        onJogState.value(JogVector.Zero)
        knobState.springBack()
    }
}

@Composable
private fun JogPadCanvas(
    enabled: Boolean,
    knobState: JogKnobState,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val surfaceHigh = scheme.surfaceContainerHighest
    val surfaceLow = scheme.surfaceContainerLow
    val ringColor = scheme.outlineVariant
    val tickColor = scheme.outline

    Spacer(
        modifier
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .drawWithCache {
                val r = size.minDimension / 2f
                if (r <= 0f) return@drawWithCache onDrawBehind {}
                val centerOffset = Offset(size.width / 2f, size.height / 2f)
                val baseBrush = Brush.radialGradient(
                    colors = listOf(surfaceHigh, surfaceLow),
                    center = centerOffset,
                    radius = r,
                )
                val outerRadius = (r - 1.dp.toPx()).coerceAtLeast(0f)
                val outerStroke = Stroke(1.5.dp.toPx())
                val deadZoneRadius = r * JOG_DEFAULT_DEAD_ZONE.toFloat()
                val deadZoneStroke = Stroke(1.dp.toPx())
                val tick = r * 0.08f
                val tickStrokeWidth = 2.dp.toPx()
                val cardinalTicks = CardinalDirections.map { direction ->
                    val start = centerOffset + direction * (r - tick * 2.2f)
                    val end = centerOffset + direction * (r - tick)
                    start to end
                }
                val knobTravel = r * KNOB_TRAVEL_RATIO
                val knobRadius = r * KNOB_RADIUS_RATIO
                val shadowOffset = Offset(0f, 4.dp.toPx())
                val shadowColor = Color.Black.copy(alpha = 0.18f)
                val highlightColor = Color.White.copy(alpha = 0.25f)
                val highlightRadius = knobRadius * 0.55f
                val highlightStroke = Stroke(1.dp.toPx())
                val knobBrush = Brush.linearGradient(
                    colors = listOf(Champagne, Bronze),
                    start = Offset(-knobRadius, -knobRadius),
                    end = Offset(knobRadius, knobRadius),
                )

                onDrawBehind {
                    drawCircle(brush = baseBrush, radius = r, center = centerOffset)
                    drawCircle(color = ringColor, radius = outerRadius, center = centerOffset, style = outerStroke)
                    drawCircle(color = ringColor, radius = deadZoneRadius, center = centerOffset, style = deadZoneStroke)
                    for (index in cardinalTicks.indices) {
                        val (start, end) = cardinalTicks[index]
                        drawLine(color = tickColor, start = start, end = end, strokeWidth = tickStrokeWidth)
                    }
                    val knobCenter = centerOffset + knobState.offset * knobTravel
                    translate(left = knobCenter.x, top = knobCenter.y) {
                        drawCircle(color = shadowColor, radius = knobRadius, center = shadowOffset)
                        drawCircle(brush = knobBrush, radius = knobRadius, center = Offset.Zero)
                        drawCircle(
                            color = highlightColor,
                            radius = highlightRadius,
                            center = Offset.Zero,
                            style = highlightStroke,
                        )
                    }
                }
            },
    )
}

@Composable
internal fun JogPadDisabledHint(
    hint: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Text(
        text = hint,
        style = MaterialTheme.typography.labelMedium,
        color = scheme.onSurface,
        textAlign = TextAlign.Center,
        // No line cap: recovery hints carry their own line breaks and must not lose their last step when a
        // narrow landscape pad or large font wraps them; the pad's height still bounds the text.
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .background(
                color = scheme.surfaceContainerHigh.copy(alpha = 0.92f),
                shape = MaterialTheme.shapes.medium,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp)
            // Parent Box already exposes disabledHint via stateDescription.
            .clearAndSetSemantics {},
    )
}

@Preview(name = "JogPad Light", showBackground = true)
@Preview(name = "JogPad Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun JogPadPreview() {
    CamxTheme {
        Surface {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                JogPad(
                    enabled = true,
                    disabledHint = "",
                    onJog = {},
                    onNudge = {},
                    modifier = Modifier.size(180.dp),
                )
                JogPad(
                    enabled = false,
                    disabledHint = "Arm the motors to move",
                    onJog = {},
                    onNudge = {},
                    modifier = Modifier.size(180.dp),
                )
            }
        }
    }
}
