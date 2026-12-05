package dev.camx.remote.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.Preset

/** 4 × 2 grid. Tap recalls a preset; long-press saves or clears it. */
@Composable
fun PresetGrid(presets: List<Preset>, onRecall: (Int) -> Unit, onEdit: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (row in 0 until PRESET_SLOTS / 4) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (column in 0 until 4) {
                    val slot = row * 4 + column
                    PresetTile(slot, presets.getOrNull(slot) ?: Preset(), { onRecall(slot) }, { onEdit(slot) }, Modifier.weight(1f))
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PresetTile(slot: Int, preset: Preset, onClick: () -> Unit, onLongClick: () -> Unit, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val title = preset.name.ifEmpty { if (preset.valid) "Preset ${slot + 1}" else "Empty" }
    val detail = if (preset.valid) "${formatDegrees(preset.pan, 0)} ${formatDegrees(preset.tilt, 0)}" else " "
    Column(
        modifier
            .aspectRatio(0.95f)
            .clip(MaterialTheme.shapes.large)
            .background(if (preset.valid) scheme.primaryContainer else scheme.surfaceContainerHigh)
            .combinedClickable(
                role = Role.Button,
                onClickLabel = if (preset.valid) "Move to preset" else null,
                onLongClickLabel = "Save or clear preset",
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .clearAndSetSemantics {
                contentDescription = if (preset.valid) {
                    "Preset ${slot + 1}, $title, pan ${formatDegrees(preset.pan)}, tilt ${formatDegrees(preset.tilt)}"
                } else {
                    "Preset ${slot + 1}, empty"
                }
            }
            .padding(10.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("${slot + 1}", style = MaterialTheme.typography.labelLarge, color = scheme.primary)
        Column {
            Text(title, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                detail,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
