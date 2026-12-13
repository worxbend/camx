package dev.camx.remote.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.camx.remote.client.REQUEST_TIMEOUT_MS
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.protocol.SPEED_SCALE_STEP
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val WIDE_LAYOUT_MIN_WIDTH = 600.dp
private val TALL_WIDE_MIN_HEIGHT = 580.dp
private val MAX_JOG_PAD_SIZE = 340.dp
private val PROGRESS_BAR_HEIGHT = 2.dp
private val TightPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
private const val LARGE_FONT_SCALE_THRESHOLD = 1.3f

private val SPEED_RANGE = SPEED_SCALE_MIN.toFloat()..SPEED_SCALE_MAX.toFloat()
private val SPEED_STEPS_PER_UNIT = (1.0 / SPEED_SCALE_STEP).roundToInt()
private val SPEED_SLIDER_STEPS =
    (((SPEED_SCALE_MAX - SPEED_SCALE_MIN) / SPEED_SCALE_STEP).roundToInt() - 1).coerceAtLeast(0)

private const val DIALOG_TAG_REFERENCE = "reference"
private const val DIALOG_TAG_PRESET = "preset"

@Immutable
internal sealed interface RemoteAction {
    data object Disconnect : RemoteAction
    data object RequestToken : RemoteAction
    data object Arm : RemoteAction
    data object Disarm : RemoteAction
    data object OpenReference : RemoteAction
    data class SetReference(val pan: Double, val tilt: Double) : RemoteAction
    data object Center : RemoteAction
    data class SetSpeed(val speed: Double) : RemoteAction
    data class RecallPreset(val slot: Int) : RemoteAction
    data class EditPreset(val slot: Int) : RemoteAction
    data class SavePreset(val slot: Int, val name: String) : RemoteAction
    data class ClearPreset(val slot: Int) : RemoteAction
    data object Stop : RemoteAction
    data class Jog(val vector: JogVector) : RemoteAction
    data class Nudge(val vector: JogVector) : RemoteAction
}

internal sealed interface SpeedOverride {
    data object None : SpeedOverride
    data class Dragging(val value: Float) : SpeedOverride
    data class Pending(val scale: Double, val requestId: Long) : SpeedOverride
}

private class RequestIdCounter(var next: Long = 1L)

internal sealed interface RemoteDialog {
    data object Reference : RemoteDialog
    data class Preset(val slot: Int) : RemoteDialog
}

internal val RemoteDialogSaver = listSaver<RemoteDialog?, Any>(
    save = { dialog ->
        when (dialog) {
            null -> emptyList()
            RemoteDialog.Reference -> listOf(DIALOG_TAG_REFERENCE)
            is RemoteDialog.Preset -> listOf(DIALOG_TAG_PRESET, dialog.slot)
        }
    },
    restore = { saved ->
        when (saved.firstOrNull()) {
            DIALOG_TAG_REFERENCE -> RemoteDialog.Reference
            DIALOG_TAG_PRESET -> (saved.getOrNull(1) as? Int)
                ?.takeIf { it in 0 until PRESET_SLOTS }
                ?.let(RemoteDialog::Preset)
            else -> null
        }
    },
)

/** Stateful route connecting [RemoteRouteState] and modal dialogs to the stateless [RemoteContent]. */
@Composable
internal fun RemoteScreen(
    routeState: RemoteRouteState,
    snackbarHostState: SnackbarHostState?,
    onAction: (RemoteAction) -> Unit,
    isActive: Boolean = true,
) {
    val uiModel = routeState.uiModel
    var activeDialog by rememberSaveable(routeState.device.key, stateSaver = RemoteDialogSaver) {
        mutableStateOf<RemoteDialog?>(null)
    }

    LaunchedEffect(isActive) {
        if (!isActive) activeDialog = null
    }

    RemoteContent(
        uiModel = uiModel,
        snackbarHostState = snackbarHostState,
        onAction = { action ->
            if (!isActive) return@RemoteContent
            when (action) {
                RemoteAction.OpenReference -> activeDialog = RemoteDialog.Reference
                is RemoteAction.EditPreset -> activeDialog = RemoteDialog.Preset(action.slot)
                else -> onAction(action)
            }
        },
    )

    if (!isActive) return
    when (val dialog = activeDialog) {
        null -> Unit
        RemoteDialog.Reference -> routeState.referenceDialog?.let { reference ->
            ReferenceDialog(
                panAxis = reference.panAxis,
                tiltAxis = reference.tiltAxis,
                lastPose = reference.lastPose,
                canReference = uiModel.controls.canReference,
                onDismiss = { activeDialog = null },
                onConfirm = { pan, tilt ->
                    activeDialog = null
                    onAction(RemoteAction.SetReference(pan, tilt))
                },
            )
        }
        is RemoteDialog.Preset -> {
            val preset = uiModel.presets.items.getOrNull(dialog.slot) ?: Preset()
            PresetDialog(
                slot = dialog.slot,
                preset = preset,
                availability = uiModel.presetEditAvailability,
                onSave = { name ->
                    activeDialog = null
                    onAction(RemoteAction.SavePreset(dialog.slot, name))
                },
                onClear = {
                    activeDialog = null
                    onAction(RemoteAction.ClearPreset(dialog.slot))
                },
                onDismiss = { activeDialog = null },
            )
        }
    }
}

/** Stateless remote presentation consuming narrow immutable state slices for Strong Skipping. */
@Composable
internal fun RemoteContent(
    uiModel: RemoteUiModel,
    snackbarHostState: SnackbarHostState?,
    onAction: (RemoteAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Read container dimensions directly instead of BoxWithConstraints to avoid extra subcomposition.
    val containerSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val isWideLayout = with(density) { containerSize.width.toDp() >= WIDE_LAYOUT_MIN_WIDTH }
    val showReadoutInLeftPane = with(density) { containerSize.height.toDp() >= TALL_WIDE_MIN_HEIGHT }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets.displayCutout),
        snackbarHost = {
            snackbarHostState?.let { hostState ->
                SnackbarHost(hostState)
            }
        },
        topBar = {
            RemoteTopBar(
                state = uiModel.topBar,
                onDisconnect = { onAction(RemoteAction.Disconnect) },
            )
        },
        bottomBar = {
            if (!isWideLayout) {
                StopBar(onStop = { onAction(RemoteAction.Stop) })
            }
        },
    ) { padding ->
        if (isWideLayout) {
            WideRemoteBody(
                uiModel = uiModel,
                showReadoutInLeftPane = showReadoutInLeftPane,
                onAction = onAction,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            )
        } else {
            CompactRemoteBody(
                uiModel = uiModel,
                onAction = onAction,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            )
        }
    }
}

@Composable
private fun CompactRemoteBody(
    uiModel: RemoteUiModel,
    onAction: (RemoteAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (uiModel.showUnauthorizedBanner) {
            UnauthorizedCard(onRequestToken = { onAction(RemoteAction.RequestToken) })
        }
        StatusRow(state = uiModel.statusRow)
        ReadoutCard(state = uiModel.readout)
        JogPad(
            enabled = uiModel.jogPad.canJog,
            disabledHint = uiModel.jogPad.jogHint,
            onJog = { onAction(RemoteAction.Jog(it)) },
            onNudge = { onAction(RemoteAction.Nudge(it)) },
            modifier = Modifier
                .widthIn(max = MAX_JOG_PAD_SIZE)
                .fillMaxWidth(),
        )
        ControlsCard(
            state = uiModel.controls,
            onAction = onAction,
        )
        PresetsCard(
            state = uiModel.presets,
            onRecall = { onAction(RemoteAction.RecallPreset(it)) },
            onEdit = { onAction(RemoteAction.EditPreset(it)) },
        )
    }
}

@Composable
private fun WideRemoteBody(
    uiModel: RemoteUiModel,
    showReadoutInLeftPane: Boolean,
    onAction: (RemoteAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Column(
            modifier = Modifier
                .weight(0.45f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (showReadoutInLeftPane) {
                ReadoutCard(state = uiModel.readout)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                JogPad(
                    enabled = uiModel.jogPad.canJog,
                    disabledHint = uiModel.jogPad.jogHint,
                    onJog = { onAction(RemoteAction.Jog(it)) },
                    onNudge = { onAction(RemoteAction.Nudge(it)) },
                    modifier = Modifier.sizeIn(maxWidth = MAX_JOG_PAD_SIZE, maxHeight = MAX_JOG_PAD_SIZE),
                )
            }
            StopButton(
                onStop = { onAction(RemoteAction.Stop) },
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        Column(
            modifier = Modifier
                .weight(0.55f)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (uiModel.showUnauthorizedBanner) {
                UnauthorizedCard(onRequestToken = { onAction(RemoteAction.RequestToken) })
            }
            StatusRow(state = uiModel.statusRow)
            if (!showReadoutInLeftPane) {
                ReadoutCard(state = uiModel.readout)
            }
            ControlsCard(
                state = uiModel.controls,
                onAction = onAction,
            )
            PresetsCard(
                state = uiModel.presets,
                onRecall = { onAction(RemoteAction.RecallPreset(it)) },
                onEdit = { onAction(RemoteAction.EditPreset(it)) },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteTopBar(
    state: RemoteTopBarState,
    onDisconnect: () -> Unit,
) {
    Column {
        CenterAlignedTopAppBar(
            title = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = state.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = state.subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = onDisconnect) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to cameras")
                }
            },
            windowInsets = TopAppBarDefaults.windowInsets.union(
                WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
            ),
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )
        // Reserve constant height so toggling the indicator never shifts the JogPad underneath.
        Box(Modifier.fillMaxWidth().height(PROGRESS_BAR_HEIGHT)) {
            if (state.showProgress) {
                LinearProgressIndicator(Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun UnauthorizedCard(
    onRequestToken: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionCard(modifier = modifier) {
        Column(
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Assertive
            },
        ) {
            Text("Wrong API token", style = MaterialTheme.typography.titleMedium)
            Text("The camera refused the stored token.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GradientButton("Enter token", onClick = onRequestToken, modifier = Modifier.fillMaxWidth())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusRow(
    state: StatusRowState,
    modifier: Modifier = Modifier,
) {
    if (state.isEmpty) return
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (badge in state.badges) {
            val pillModifier = if (badge.tone == Tone.Bad) {
                Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Assertive }
            } else {
                Modifier
            }
            StatusPill(text = badge.text, tone = badge.tone, modifier = pillModifier)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReadoutCard(
    state: ReadoutState,
    modifier: Modifier = Modifier,
) {
    SectionCard(modifier) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AngleDial(
                label = "Pan",
                degrees = state.panDegrees,
                min = state.panMin,
                max = state.panMax,
                readout = state.panReadout,
            )
            AngleDial(
                label = "Tilt",
                degrees = state.tiltDegrees,
                min = state.tiltMin,
                max = state.tiltMax,
                readout = state.tiltReadout,
            )
        }
        Text(
            text = state.footnote,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlsCard(
    state: ControlsState,
    onAction: (RemoteAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val useWrappingRow = LocalDensity.current.fontScale >= LARGE_FONT_SCALE_THRESHOLD
    SectionCard(modifier) {
        if (useWrappingRow) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PrimaryControlButtons(state = state, onAction = onAction)
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PrimaryControlButtons(state = state, onAction = onAction, modifier = Modifier.weight(1f))
            }
        }
        if (state.supportsV11) {
            SpeedSlider(
                state = state.speed,
                onSpeedChange = { onAction(RemoteAction.SetSpeed(it)) },
            )
        }
    }
}

@Composable
private fun PrimaryControlButtons(
    state: ControlsState,
    onAction: (RemoteAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.armed) {
        FilledTonalButton(
            onClick = { onAction(RemoteAction.Disarm) },
            enabled = state.canDisarm,
            contentPadding = TightPadding,
            modifier = modifier.heightIn(min = 52.dp),
        ) {
            Text("Disarm", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    } else {
        GradientButton(
            text = "Arm",
            onClick = { onAction(RemoteAction.Arm) },
            enabled = state.canArm,
            contentPadding = TightPadding,
            modifier = modifier,
        )
    }
    OutlinedButton(
        onClick = { onAction(RemoteAction.OpenReference) },
        enabled = state.canReference,
        contentPadding = TightPadding,
        modifier = modifier.heightIn(min = 52.dp),
    ) {
        Text("Reference", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
    OutlinedButton(
        onClick = { onAction(RemoteAction.Center) },
        enabled = state.canCenter,
        contentPadding = TightPadding,
        modifier = modifier.heightIn(min = 52.dp),
    ) {
        Text("Center", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SpeedSlider(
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

@Composable
private fun PresetsCard(
    state: PresetsUiState,
    onRecall: (Int) -> Unit,
    onEdit: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionCard(modifier) {
        Text("Presets", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(
            text = state.subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PresetGrid(
            state = state,
            onRecall = onRecall,
            onEdit = onEdit,
        )
    }
}

@Composable
private fun StopBar(onStop: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(
                WindowInsets.navigationBars.union(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal),
                ),
            )
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        StopButton(onStop = onStop)
    }
}

@Composable
private fun StopButton(
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    Button(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.Reject)
            onStop()
        },
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(containerColor = StopRed, contentColor = Color.White),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .semantics { contentDescription = "Emergency stop" },
    ) {
        Text(
            text = "STOP",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.clearAndSetSemantics {},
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
