package dev.camx.remote.app.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.shapeJog
import kotlin.math.hypot

private const val NUDGE = 0.3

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
) {
    val haptics = LocalHapticFeedback.current
    val jog by rememberUpdatedState(onJog)
    var knob by remember { mutableStateOf(Offset.Zero) }
    var dragging by remember { mutableStateOf(false) }
    val shown by animateOffsetAsState(
        targetValue = knob,
        animationSpec = if (dragging) snap() else spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow),
        label = "knob",
    )
    val scheme = MaterialTheme.colorScheme

    Box(
        modifier
            .aspectRatio(1f)
            .semantics {
                contentDescription = "Jog pad"
                stateDescription = if (enabled) "Drag to move pan and tilt. Release to brake." else disabledHint
                if (enabled) {
                    customActions = listOf(
                        CustomAccessibilityAction("Nudge left") { onNudge(JogVector(-NUDGE, 0.0)); true },
                        CustomAccessibilityAction("Nudge right") { onNudge(JogVector(NUDGE, 0.0)); true },
                        CustomAccessibilityAction("Nudge up") { onNudge(JogVector(0.0, NUDGE)); true },
                        CustomAccessibilityAction("Nudge down") { onNudge(JogVector(0.0, -NUDGE)); true },
                    )
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val radius = size.width / 2f
                    val center = Offset(radius, size.height / 2f)
                    var engaged = false
                    fun follow(position: Offset) {
                        var unit = (position - center) / radius
                        val length = hypot(unit.x, unit.y)
                        if (length > 1f) unit /= length
                        knob = unit
                        val vector = shapeJog(unit.x.toDouble(), -unit.y.toDouble())
                        if (!vector.isZero && !engaged) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        engaged = !vector.isZero
                        jog(vector)
                    }
                    dragging = true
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
                        // Lift, cancel or recomposition: always brake.
                        dragging = false
                        knob = Offset.Zero
                        jog(JogVector.Zero)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize().alpha(if (enabled) 1f else 0.45f)) {
            val r = size.minDimension / 2
            drawCircle(Brush.radialGradient(listOf(scheme.surfaceContainerHighest, scheme.surfaceContainerLow), radius = r))
            drawCircle(scheme.outlineVariant, radius = r - 1.dp.toPx(), style = Stroke(1.5.dp.toPx()))
            drawCircle(scheme.outlineVariant, radius = r * 0.15f, style = Stroke(1.dp.toPx()))
            val tick = r * 0.08f
            for ((dx, dy) in listOf(0f to -1f, 0f to 1f, -1f to 0f, 1f to 0f)) {
                drawLine(
                    scheme.outline,
                    start = center + Offset(dx, dy) * (r - tick * 2.2f),
                    end = center + Offset(dx, dy) * (r - tick),
                    strokeWidth = 2.dp.toPx(),
                )
            }
            val knobCenter = center + shown * (r * 0.72f)
            val knobR = r * 0.24f
            drawCircle(Color.Black.copy(alpha = 0.18f), radius = knobR, center = knobCenter + Offset(0f, 4.dp.toPx()))
            drawCircle(
                Brush.linearGradient(listOf(Champagne, Bronze), start = knobCenter - Offset(knobR, knobR), end = knobCenter + Offset(knobR, knobR)),
                radius = knobR,
                center = knobCenter,
            )
            drawCircle(Color.White.copy(alpha = 0.25f), radius = knobR * 0.55f, center = knobCenter, style = Stroke(1.dp.toPx()))
        }
        if (!enabled) {
            Text(
                disabledHint,
                style = MaterialTheme.typography.titleSmall,
                color = scheme.onSurface,
                textAlign = TextAlign.Center,
                // Sits below the knob so the two never overlap.
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 32.dp, vertical = 36.dp),
            )
        }
    }
}
