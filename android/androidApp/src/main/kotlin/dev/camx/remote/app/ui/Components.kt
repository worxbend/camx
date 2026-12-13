package dev.camx.remote.app.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

internal const val LARGE_FONT_SCALE_THRESHOLD = 1.3f

private val DefaultGradientButtonPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp)

/** Primary action in the champagne finish. */
@Composable
fun GradientButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = DefaultGradientButtonPadding,
) {
    // Provide OnChampagne so Material 3's press ripple stays legible over champagne in dark mode too.
    CompositionLocalProvider(LocalContentColor provides OnChampagne) {
        Box(
            modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 52.dp)
                .alpha(if (enabled) 1f else DISABLED_ALPHA) // before background so the whole button fades
                .clip(CircleShape)
                .background(ChampagneGradient)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(contentPadding),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = OnChampagne,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Rounded surface used for every section. */
@Composable
fun SectionCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}

enum class Tone { Neutral, Good, Warn, Bad }

@Composable
fun StatusPill(text: String, tone: Tone, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val dot = when (tone) {
        Tone.Neutral -> scheme.outline
        Tone.Good -> scheme.primary
        Tone.Warn -> Amber
        Tone.Bad -> StopRed
    }
    Row(
        modifier
            .background(scheme.surfaceContainerHigh, CircleShape)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(dot, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Preview(name = "GradientButton Light", showBackground = true)
@Preview(name = "GradientButton Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun GradientButtonPreview() {
    CamxTheme {
        Surface {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GradientButton(text = "Arm", onClick = {})
                GradientButton(text = "Connect", onClick = {}, enabled = false)
            }
        }
    }
}

@Preview(name = "SectionCard Light", showBackground = true)
@Preview(name = "SectionCard Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SectionCardPreview() {
    CamxTheme {
        Surface {
            SectionCard(modifier = Modifier.padding(16.dp)) {
                Text("Camera status", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Open-loop estimate from the last reference.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Preview(name = "StatusPill Light", showBackground = true)
@Preview(name = "StatusPill Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun StatusPillPreview() {
    CamxTheme {
        Surface {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusPill("At rest", Tone.Neutral)
                    StatusPill("Armed", Tone.Good)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusPill("No reference", Tone.Warn)
                    StatusPill("STOP latched", Tone.Bad)
                }
            }
        }
    }
}
