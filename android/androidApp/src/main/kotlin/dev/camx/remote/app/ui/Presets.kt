package dev.camx.remote.app.ui

import android.content.res.Configuration
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.Preset

private const val PRESET_COLUMNS_WIDE = 4
private const val PRESET_COLUMNS_COMPACT = 2
// Text width per 4-column tile is (panel - 40 card - 30 gaps) / 4 - 20 tile padding. From 316 dp it fits each
// stacked angle line ("-170°", about 32 dp x fontScale in labelSmall) below LARGE_FONT_SCALE_THRESHOLD.
private val COMPACT_PRESET_PANEL_WIDTH = 316.dp
private val COMPACT_OUTER_HORIZONTAL_PADDING = 40.dp
private val PRESET_ROWS_4_COL: List<List<Int>> = (0 until PRESET_SLOTS).chunked(PRESET_COLUMNS_WIDE)
private val PRESET_ROWS_2_COL: List<List<Int>> = (0 until PRESET_SLOTS).chunked(PRESET_COLUMNS_COMPACT)
private val EMPTY_PRESET = Preset()

internal enum class PresetTapMode {
    Recall,
    EditWhenRecallUnavailable,
    SaveEmpty,
    Disabled,
}

internal fun resolvePresetTapMode(
    presetValid: Boolean,
    canRecall: Boolean,
    canEdit: Boolean,
): PresetTapMode = when {
    presetValid && canRecall -> PresetTapMode.Recall
    presetValid && canEdit -> PresetTapMode.EditWhenRecallUnavailable
    !presetValid && canEdit -> PresetTapMode.SaveEmpty
    else -> PresetTapMode.Disabled
}

internal fun resolvePresetColumnsForPanel(panelWidthDp: Dp, fontScale: Float): Int {
    val useTwoColumns = !panelWidthDp.value.isFinite() ||
        panelWidthDp < COMPACT_PRESET_PANEL_WIDTH ||
        !fontScale.isFinite() ||
        fontScale >= LARGE_FONT_SCALE_THRESHOLD
    return if (useTwoColumns) PRESET_COLUMNS_COMPACT else PRESET_COLUMNS_WIDE
}

internal fun resolvePresetColumns(windowWidthDp: Dp, fontScale: Float): Int {
    val panelWidthDp = if (windowWidthDp.value.isFinite()) {
        (windowWidthDp - COMPACT_OUTER_HORIZONTAL_PADDING).coerceAtLeast(0.dp)
    } else {
        Dp.Unspecified
    }
    return resolvePresetColumnsForPanel(panelWidthDp = panelWidthDp, fontScale = fontScale)
}

/** Adaptive 4 × 2 (or 2 × 4 on narrow/large-font displays) preset grid. */
@Composable
fun PresetGrid(
    state: PresetsUiState,
    onRecall: (Int) -> Unit,
    onEdit: (Int) -> Unit,
    modifier: Modifier = Modifier,
    columns: Int? = null,
) {
    val resolvedColumns = if (columns != null) {
        columns
    } else {
        // Fallback for standalone callers; reads container width directly to avoid BoxWithConstraints subcomposition.
        val containerWidthPx = LocalWindowInfo.current.containerSize.width
        val density = LocalDensity.current
        with(density) {
            resolvePresetColumns(
                windowWidthDp = containerWidthPx.toDp(),
                fontScale = fontScale,
            )
        }
    }
    val rows = if (resolvedColumns <= PRESET_COLUMNS_COMPACT) PRESET_ROWS_2_COL else PRESET_ROWS_4_COL

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (rowSlots in rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (slot in rowSlots) {
                    PresetTile(
                        slot = slot,
                        preset = state.items.getOrNull(slot) ?: EMPTY_PRESET,
                        canRecall = state.canRecallPreset,
                        canEdit = state.canEditPreset,
                        onRecall = onRecall,
                        onEdit = onEdit,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

internal data class PresetTileCopy(
    val title: String,
    /** Pan and tilt on separate lines: side by side they were ellipsized on 4-column phone tiles. */
    val detail: String,
    val spokenDescription: String,
)

internal fun presetTileCopy(slot: Int, preset: Preset): PresetTileCopy {
    val title = preset.name.ifEmpty { if (preset.valid) "Preset ${slot + 1}" else "Empty" }
    val detail = if (preset.valid) {
        "${formatDegrees(preset.pan, 0)}\n${formatDegrees(preset.tilt, 0)}"
    } else {
        " "
    }
    val spokenDescription = if (preset.valid) {
        val namePart = if (preset.name.isNotEmpty()) ", ${preset.name}" else ""
        "Preset ${slot + 1}$namePart, pan ${formatDegrees(preset.pan)}, tilt ${formatDegrees(preset.tilt)}"
    } else {
        "Preset ${slot + 1}, empty"
    }
    return PresetTileCopy(title = title, detail = detail, spokenDescription = spokenDescription)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PresetTile(
    slot: Int,
    preset: Preset,
    canRecall: Boolean,
    canEdit: Boolean,
    onRecall: (Int) -> Unit,
    onEdit: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val copy = remember(slot, preset) { presetTileCopy(slot, preset) }
    val containerColor = if (preset.valid) scheme.primaryContainer else scheme.surfaceContainerHigh
    val titleColor = if (preset.valid) scheme.onPrimaryContainer else scheme.onSurface
    val metaColor = if (preset.valid) scheme.onPrimaryContainer else scheme.onSurfaceVariant
    val tapMode = resolvePresetTapMode(
        presetValid = preset.valid,
        canRecall = canRecall,
        canEdit = canEdit,
    )
    val interactive = tapMode != PresetTapMode.Disabled

    Column(
        modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 76.dp)
            .alpha(if (interactive) 1f else DISABLED_ALPHA)
            .clip(MaterialTheme.shapes.large)
            .background(containerColor)
            .combinedClickable(
                enabled = interactive,
                role = Role.Button,
                onClickLabel = when (tapMode) {
                    PresetTapMode.Recall -> "Move to preset"
                    PresetTapMode.EditWhenRecallUnavailable -> "Save or clear preset"
                    PresetTapMode.SaveEmpty -> "Save preset"
                    PresetTapMode.Disabled -> null
                },
                onLongClickLabel = if (canEdit) "Save or clear preset" else null,
                onClick = {
                    when (tapMode) {
                        PresetTapMode.Recall -> onRecall(slot)
                        PresetTapMode.EditWhenRecallUnavailable,
                        PresetTapMode.SaveEmpty,
                        -> onEdit(slot)
                        PresetTapMode.Disabled -> Unit
                    }
                },
                onLongClick = if (canEdit) {
                    { onEdit(slot) }
                } else {
                    null
                },
            )
            .clearAndSetSemantics {
                contentDescription = copy.spokenDescription
                if (tapMode == PresetTapMode.EditWhenRecallUnavailable) {
                    stateDescription = "Recall unavailable; tap or hold to save or clear"
                }
            }
            .padding(10.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("${slot + 1}", style = MaterialTheme.typography.labelLarge, color = metaColor)
        Column {
            Text(
                text = copy.title,
                style = MaterialTheme.typography.labelMedium,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = copy.detail,
                style = NumericLabelSmallStyle,
                color = metaColor,
                minLines = 2, // empty tiles keep the height of saved ones
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Preview(name = "PresetGrid Light", showBackground = true)
@Preview(name = "PresetGrid Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Preview(name = "PresetGrid Large Font", showBackground = true, fontScale = 1.5f)
@Composable
private fun PresetGridPreview() {
    val state = remember {
        PresetsUiState(
            items = listOf(
                Preset(valid = true, pan = 0.0, tilt = 0.0, name = "Center"),
                Preset(valid = true, pan = -45.0, tilt = 12.0, name = "Desk"),
                Preset(valid = true, pan = 90.0, tilt = -10.0, name = ""),
                Preset(),
                Preset(),
                Preset(valid = true, pan = 165.0, tilt = 40.0, name = "Whiteboard"),
            ),
            canRecallPreset = true,
            canEditPreset = true,
            supportsV11 = true,
        )
    }
    CamxTheme {
        Surface {
            PresetGrid(
                state = state,
                onRecall = {},
                onEdit = {},
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}
