package dev.camx.remote.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

private const val START = 135f
private const val SWEEP = 270f

fun formatDegrees(value: Double, decimals: Int = 1): String =
    String.format(Locale.US, "%+.${decimals}f°", value).replace("-", "−")

/** Small arc gauge: [min]..[max] across 270°, arc from zero to the present angle. */
@Composable
fun AngleDial(label: String, degrees: Double?, min: Double, max: Double, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val value = (degrees ?: 0.0).coerceIn(min, max)
    val fraction by animateFloatAsState(((value - min) / (max - min)).toFloat(), label = "dial")
    val zero = ((0.0 - min) / (max - min)).toFloat()
    val readout = degrees?.let { formatDegrees(it) } ?: "—"
    Column(
        modifier.clearAndSetSemantics {
            contentDescription = "$label $readout, limits ${formatDegrees(min, 0)} to ${formatDegrees(max, 0)}"
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(Modifier.size(84.dp)) {
            val stroke = 6.dp.toPx()
            val arcSize = Size(size.width - stroke, size.height - stroke)
            val topLeft = Offset(stroke / 2, stroke / 2)
            drawArc(scheme.outlineVariant, START, SWEEP, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            val from = START + SWEEP * minOf(zero, fraction)
            val span = SWEEP * kotlin.math.abs(fraction - zero)
            drawArc(ChampagneGradient, from, span, false, topLeft, arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            val angle = Math.toRadians((START + SWEEP * fraction).toDouble())
            val r = arcSize.width / 2
            drawCircle(scheme.primary, radius = stroke, center = center + Offset((cos(angle) * r).toFloat(), (sin(angle) * r).toFloat()))
            val zeroAngle = Math.toRadians((START + SWEEP * zero).toDouble())
            val inner = r - stroke * 1.6f
            drawLine(
                scheme.outline,
                center + Offset((cos(zeroAngle) * inner).toFloat(), (sin(zeroAngle) * inner).toFloat()),
                center + Offset((cos(zeroAngle) * (inner - stroke)).toFloat(), (sin(zeroAngle) * (inner - stroke)).toFloat()),
                strokeWidth = 2.dp.toPx(),
            )
        }
        Text(label.uppercase(Locale.US), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        Text(readout, style = NumericStyle)
        Text(
            "${formatDegrees(min, 0)} … ${formatDegrees(max, 0)}",
            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
            color = scheme.onSurfaceVariant,
        )
    }
}
