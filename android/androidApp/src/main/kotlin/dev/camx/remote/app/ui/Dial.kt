package dev.camx.remote.app.ui

import android.content.res.Configuration
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private const val START = 135f
private const val SWEEP = 270f

internal data class DialFractions(
    val current: Float,
    val zero: Float,
)

internal fun computeDialFractions(degrees: Double?, min: Double, max: Double): DialFractions {
    val span = max - min
    if (!min.isFinite() || !max.isFinite() || !span.isFinite() || span <= 0.0) {
        return DialFractions(current = 0.5f, zero = 0.5f)
    }
    val zero = ((0.0 - min) / span).toFloat().coerceIn(0f, 1f)
    val finiteDegrees = degrees?.takeIf(Double::isFinite)
    val current = if (finiteDegrees == null) {
        zero
    } else {
        ((finiteDegrees.coerceIn(min, max) - min) / span).toFloat().coerceIn(0f, 1f)
    }
    return DialFractions(current = current, zero = zero)
}

/** Small arc gauge: [min]..[max] across 270°, arc from zero to the present angle. */
@Composable
fun AngleDial(
    label: String,
    degrees: Double?,
    min: Double,
    max: Double,
    modifier: Modifier = Modifier,
    readout: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val fractions = computeDialFractions(degrees, min, max)
    val animatedFraction = animateFloatAsState(targetValue = fractions.current, label = "dial")
    val zero = fractions.zero
    val finiteDegrees = degrees?.takeIf(Double::isFinite)
    val displayReadout = readout ?: finiteDegrees?.let { formatDegrees(it) } ?: UNKNOWN_READOUT
    val spokenReadout = if (displayReadout == UNKNOWN_READOUT) "unknown" else displayReadout
    val (limitsText, spokenLimits) = remember(min, max) {
        val minText = formatDegrees(min, 0)
        val maxText = formatDegrees(max, 0)
        "$minText … $maxText" to "limits $minText to $maxText"
    }
    val uppercaseLabel = remember(label) { label.uppercase(Locale.US) }
    val trackColor = scheme.outlineVariant
    val indicatorColor = scheme.primary
    val tickColor = scheme.outline

    Column(
        modifier.clearAndSetSemantics {
            contentDescription = "$label $spokenReadout, $spokenLimits"
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Spacer(
            Modifier
                .size(84.dp)
                .drawWithCache {
                    if (size.minDimension <= 0f) return@drawWithCache onDrawBehind {}
                    val strokeWidth = 6.dp.toPx()
                    val arcStroke = Stroke(strokeWidth, cap = StrokeCap.Round)
                    val arcSize = Size(
                        (size.width - strokeWidth).coerceAtLeast(0f),
                        (size.height - strokeWidth).coerceAtLeast(0f),
                    )
                    val topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f)
                    val radius = arcSize.width / 2f
                    val centerOffset = Offset(size.width / 2f, size.height / 2f)
                    val zeroAngle = Math.toRadians((START + SWEEP * zero).toDouble())
                    val zeroCos = cos(zeroAngle).toFloat()
                    val zeroSin = sin(zeroAngle).toFloat()
                    val inner = radius - strokeWidth * 1.6f
                    val zeroStart = centerOffset + Offset(zeroCos * inner, zeroSin * inner)
                    val zeroEnd = centerOffset + Offset(
                        zeroCos * (inner - strokeWidth),
                        zeroSin * (inner - strokeWidth),
                    )
                    val tickStrokeWidth = 2.dp.toPx()

                    onDrawBehind {
                        val fraction = animatedFraction.value
                        drawArc(trackColor, START, SWEEP, false, topLeft, arcSize, style = arcStroke)
                        val from = START + SWEEP * minOf(zero, fraction)
                        val sweepSpan = SWEEP * abs(fraction - zero)
                        drawArc(ChampagneGradient, from, sweepSpan, false, topLeft, arcSize, style = arcStroke)
                        val angle = Math.toRadians((START + SWEEP * fraction).toDouble())
                        drawCircle(
                            color = indicatorColor,
                            radius = strokeWidth,
                            center = centerOffset + Offset((cos(angle) * radius).toFloat(), (sin(angle) * radius).toFloat()),
                        )
                        drawLine(
                            color = tickColor,
                            start = zeroStart,
                            end = zeroEnd,
                            strokeWidth = tickStrokeWidth,
                        )
                    }
                },
        )
        Text(uppercaseLabel, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        Text(
            text = displayReadout,
            style = NumericHeadlineStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = limitsText,
            style = NumericLabelSmallStyle,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Preview(name = "AngleDial Light", showBackground = true)
@Preview(name = "AngleDial Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun AngleDialPreview() {
    CamxTheme {
        Surface {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                AngleDial(label = "Pan", degrees = -42.5, min = -170.0, max = 170.0)
                AngleDial(label = "Tilt", degrees = 18.0, min = -30.0, max = 50.0)
                AngleDial(label = "Pan", degrees = null, min = -170.0, max = 170.0)
            }
        }
    }
}
