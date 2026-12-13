package dev.camx.remote.app.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.camx.remote.discovery.DEFAULT_HTTP_PORT
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.PRESET_SLOTS
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.SPEED_SCALE_MAX
import dev.camx.remote.protocol.SPEED_SCALE_MIN
import dev.camx.remote.protocol.SPEED_SCALE_STEP
import dev.camx.remote.session.Link
import dev.camx.remote.session.SessionState
import kotlin.math.roundToInt

private val WIDE_LAYOUT_MIN_WIDTH = 600.dp
private val TALL_WIDE_MIN_HEIGHT = 580.dp
private val MAX_JOG_PAD_SIZE = 340.dp
private val PROGRESS_BAR_HEIGHT = 2.dp
private val TightPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)

private val SPEED_RANGE = SPEED_SCALE_MIN.toFloat()..SPEED_SCALE_MAX.toFloat()
private val SPEED_STEPS_PER_UNIT = (1.0 / SPEED_SCALE_STEP).roundToInt()
private val SPEED_SLIDER_STEPS =
    (((SPEED_SCALE_MAX - SPEED_SCALE_MIN) / SPEED_SCALE_STEP).roundToInt() - 1).coerceAtLeast(0)

private const val DIALOG_TAG_REFERENCE = "reference"
private const val DIALOG_TAG_PRESET = "preset"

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

/** Stateful route connecting session snapshots and modal dialogs to the stateless [RemoteContent]. */
@Composable
fun RemoteScreen(
    activeDevice: FoundDevice,
    sessionState: SessionState,
    snackbarHostState: SnackbarHostState,
    onDisconnect: () -> Unit,
    onRequestToken: () -> Unit,
    onSend: (Command) -> Unit,
    onStop: () -> Unit,
    onJog: (JogVector) -> Unit,
    onNudge: (JogVector) -> Unit,
) {
    val uiModel = remember(activeDevice, sessionState) {
        toRemoteUiModel(activeDevice, sessionState)
    }
    var activeDialog by rememberSaveable(activeDevice.key, stateSaver = RemoteDialogSaver) {
        mutableStateOf<RemoteDialog?>(null)
    }

    RemoteContent(
        uiModel = uiModel,
        snackbarHostState = snackbarHostState,
        onDisconnect = onDisconnect,
        onRequestToken = onRequestToken,
        onToggleArm = { armed -> onSend(if (armed) Command.Disarm else Command.Arm) },
        onOpenReference = { activeDialog = RemoteDialog.Reference },
        onCenter = { onSend(Command.Center) },
        onSpeedChange = { speed -> onSend(Command.Motion(speed)) },
        onRecallPreset = { slot -> onSend(Command.PresetMove(slot)) },
        onEditPreset = { slot -> activeDialog = RemoteDialog.Preset(slot) },
        onStop = onStop,
        onJog = onJog,
        onNudge = onNudge,
    )

    val device = sessionState.device
    when (val dialog = activeDialog) {
        null -> Unit
        RemoteDialog.Reference -> if (device != null) {
            ReferenceDialog(
                panAxis = device.pan,
                tiltAxis = device.tilt,
                lastPose = device.lastPose,
                onDismiss = { activeDialog = null },
                onConfirm = { pan, tilt ->
                    activeDialog = null
                    onSend(Command.Reference(pan, tilt))
                },
            )
        }
        is RemoteDialog.Preset -> if (device != null) {
            val preset = device.presets.getOrNull(dialog.slot) ?: Preset()
            PresetDialog(
                slot = dialog.slot,
                preset = preset,
                canSave = uiModel.canSavePreset,
                supportsV11 = uiModel.supportsV11,
                onSave = { name ->
                    activeDialog = null
                    onSend(Command.PresetSave(dialog.slot, name))
                },
                onClear = {
                    activeDialog = null
                    onSend(Command.PresetClear(dialog.slot))
                },
                onDismiss = { activeDialog = null },
            )
        }
    }
}

/** Stateless remote presentation consuming narrow immutable state slices for Strong Skipping. */
@Composable
fun RemoteContent(
    uiModel: RemoteUiModel,
    snackbarHostState: SnackbarHostState,
    onDisconnect: () -> Unit,
    onRequestToken: () -> Unit,
    onToggleArm: (armed: Boolean) -> Unit,
    onOpenReference: () -> Unit,
    onCenter: () -> Unit,
    onSpeedChange: (Double) -> Unit,
    onRecallPreset: (Int) -> Unit,
    onEditPreset: (Int) -> Unit,
    onStop: () -> Unit,
    onJog: (JogVector) -> Unit,
    onNudge: (JogVector) -> Unit,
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
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = { RemoteTopBar(state = uiModel.topBar, onDisconnect = onDisconnect) },
        bottomBar = {
            if (!isWideLayout) {
                StopBar(onStop = onStop)
            }
        },
    ) { padding ->
        if (isWideLayout) {
            WideRemoteBody(
                uiModel = uiModel,
                showReadoutInLeftPane = showReadoutInLeftPane,
                onRequestToken = onRequestToken,
                onToggleArm = onToggleArm,
                onOpenReference = onOpenReference,
                onCenter = onCenter,
                onSpeedChange = onSpeedChange,
                onRecallPreset = onRecallPreset,
                onEditPreset = onEditPreset,
                onStop = onStop,
                onJog = onJog,
                onNudge = onNudge,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            )
        } else {
            CompactRemoteBody(
                uiModel = uiModel,
                onRequestToken = onRequestToken,
                onToggleArm = onToggleArm,
                onOpenReference = onOpenReference,
                onCenter = onCenter,
                onSpeedChange = onSpeedChange,
                onRecallPreset = onRecallPreset,
                onEditPreset = onEditPreset,
                onJog = onJog,
                onNudge = onNudge,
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
    onRequestToken: () -> Unit,
    onToggleArm: (Boolean) -> Unit,
    onOpenReference: () -> Unit,
    onCenter: () -> Unit,
    onSpeedChange: (Double) -> Unit,
    onRecallPreset: (Int) -> Unit,
    onEditPreset: (Int) -> Unit,
    onJog: (JogVector) -> Unit,
    onNudge: (JogVector) -> Unit,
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
            UnauthorizedCard(onRequestToken = onRequestToken)
        }
        StatusRow(state = uiModel.statusRow)
        ReadoutCard(state = uiModel.readout)
        JogPad(
            enabled = uiModel.jogPad.canJog,
            disabledHint = uiModel.jogPad.jogHint,
            onJog = onJog,
            onNudge = onNudge,
            modifier = Modifier
                .widthIn(max = MAX_JOG_PAD_SIZE)
                .fillMaxWidth(),
        )
        ControlsCard(
            state = uiModel.controls,
            onToggleArm = onToggleArm,
            onOpenReference = onOpenReference,
            onCenter = onCenter,
            onSpeedChange = onSpeedChange,
        )
        PresetsCard(
            state = uiModel.presets,
            onRecall = onRecallPreset,
            onEdit = onEditPreset,
        )
    }
}

@Composable
private fun WideRemoteBody(
    uiModel: RemoteUiModel,
    showReadoutInLeftPane: Boolean,
    onRequestToken: () -> Unit,
    onToggleArm: (Boolean) -> Unit,
    onOpenReference: () -> Unit,
    onCenter: () -> Unit,
    onSpeedChange: (Double) -> Unit,
    onRecallPreset: (Int) -> Unit,
    onEditPreset: (Int) -> Unit,
    onStop: () -> Unit,
    onJog: (JogVector) -> Unit,
    onNudge: (JogVector) -> Unit,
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
                    onJog = onJog,
                    onNudge = onNudge,
                    modifier = Modifier.sizeIn(maxWidth = MAX_JOG_PAD_SIZE, maxHeight = MAX_JOG_PAD_SIZE),
                )
            }
            StopButton(onStop = onStop, modifier = Modifier.padding(bottom = 4.dp))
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
                UnauthorizedCard(onRequestToken = onRequestToken)
            }
            StatusRow(state = uiModel.statusRow)
            if (!showReadoutInLeftPane) {
                ReadoutCard(state = uiModel.readout)
            }
            ControlsCard(
                state = uiModel.controls,
                onToggleArm = onToggleArm,
                onOpenReference = onOpenReference,
                onCenter = onCenter,
                onSpeedChange = onSpeedChange,
            )
            PresetsCard(
                state = uiModel.presets,
                onRecall = onRecallPreset,
                onEdit = onEditPreset,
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
    SectionCard(
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Assertive },
    ) {
        Text("Wrong API token", style = MaterialTheme.typography.titleMedium)
        Text("The camera refused the stored token.", color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                Modifier.semantics { liveRegion = LiveRegionMode.Assertive }
            } else {
                Modifier
            }
            StatusPill(text = badge.text, tone = badge.tone, modifier = pillModifier)
        }
    }
}

@Composable
private fun ReadoutCard(
    state: ReadoutState,
    modifier: Modifier = Modifier,
) {
    SectionCard(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            AngleDial("Pan", state.panDegrees, state.panMin, state.panMax)
            AngleDial("Tilt", state.tiltDegrees, state.tiltMin, state.tiltMax)
        }
        Text(
            text = state.footnote,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

@Composable
private fun ControlsCard(
    state: ControlsState,
    onToggleArm: (Boolean) -> Unit,
    onOpenReference: () -> Unit,
    onCenter: () -> Unit,
    onSpeedChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionCard(modifier) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.armed) {
                FilledTonalButton(
                    onClick = { onToggleArm(true) },
                    enabled = state.canDisarm,
                    contentPadding = TightPadding,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp),
                ) {
                    Text("Disarm", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            } else {
                GradientButton(
                    text = "Arm",
                    onClick = { onToggleArm(false) },
                    enabled = state.canArm,
                    modifier = Modifier.weight(1f),
                )
            }
            OutlinedButton(
                onClick = onOpenReference,
                enabled = state.canReference,
                contentPadding = TightPadding,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
            ) {
                Text("Reference", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                onClick = onCenter,
                enabled = state.canCenter,
                contentPadding = TightPadding,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
            ) {
                Text("Center", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }
        if (state.supportsV11) {
            SpeedSlider(state = state, onSpeedChange = onSpeedChange)
        }
    }
}

@Composable
private fun SpeedSlider(
    state: ControlsState,
    onSpeedChange: (Double) -> Unit,
) {
    val enabled = state.canAdjustSpeed
    // Keying on enabled resets any in-flight drag when the link drops or disables without an effect.
    var dragValue by remember(enabled) { mutableStateOf<Float?>(null) }
    val activeValue = dragValue ?: state.speedScale.toFloat().coerceIn(SPEED_RANGE)
    val percent = (activeValue * 100f).roundToInt()
    val speedSummary = if (dragValue != null) {
        formatFullPadSpeedSummary(state.panMaxSpeed, state.tiltMaxSpeed, activeValue.toDouble())
    } else {
        state.fullPadSpeedSummary
    }

    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Speed", style = MaterialTheme.typography.titleSmall)
            Text(
                text = if (dragValue != null) "$percent %" else state.speedPercentLabel,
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
            value = activeValue,
            onValueChange = { if (enabled) dragValue = it },
            onValueChangeFinished = {
                val committed = dragValue
                dragValue = null
                if (enabled && committed != null) {
                    onSpeedChange(snapSpeedScale(committed))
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
            supportsEdit = state.supportsV11,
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
            .navigationBarsPadding()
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
        Text("STOP", style = MaterialTheme.typography.titleLarge)
    }
}

internal fun snapSpeedScale(raw: Float): Double {
    if (!raw.isFinite()) return SPEED_SCALE_MAX
    val quantized = (raw.toDouble() * SPEED_STEPS_PER_UNIT).roundToInt().toDouble() / SPEED_STEPS_PER_UNIT
    return quantized.coerceIn(SPEED_SCALE_MIN, SPEED_SCALE_MAX)
}

private fun formatFullPadSpeedSummary(panMax: Double, tiltMax: Double, scale: Double): String? {
    if (panMax <= 0.0 || tiltMax <= 0.0) return null
    return "Full pad: pan ${formatDegPerSecond(panMax * scale)} · tilt ${formatDegPerSecond(tiltMax * scale)}"
}

private val PreviewDevice = FoundDevice(
    key = "a1b2c30de5f6",
    name = "camx-studio",
    host = "192.168.1.40",
    port = DEFAULT_HTTP_PORT,
    firmware = "camx-mini-1.3.0",
    lastSeenMs = 1_000L,
)

private fun previewDeviceState(
    armed: Boolean,
    referenced: Boolean,
    stopped: Boolean = false,
    fault: String = "ok",
): DeviceState = DeviceState(
    apiMinor = 1,
    epoch = 10L,
    seq = 4L,
    armed = armed,
    referenced = referenced,
    stopped = stopped,
    moving = false,
    fault = fault,
    motion = MotionScales(speed = 0.75),
    axes = listOf(
        Axis(degrees = 24.5, minimum = -170.0, maximum = 170.0, speed = 60.0),
        Axis(degrees = -8.0, minimum = -30.0, maximum = 50.0, speed = 40.0),
    ),
    presets = listOf(
        Preset(valid = true, pan = 0.0, tilt = 0.0, name = "Center"),
        Preset(valid = true, pan = -45.0, tilt = 10.0, name = "Desk"),
        Preset(valid = true, pan = 90.0, tilt = -5.0, name = "Board"),
    ),
)

@Composable
private fun RemotePreviewHost(
    darkTheme: Boolean,
    sessionState: SessionState,
) {
    val model = remember(sessionState) { toRemoteUiModel(PreviewDevice, sessionState) }
    CamxTheme(darkTheme = darkTheme) {
        RemoteContent(
            uiModel = model,
            snackbarHostState = remember { SnackbarHostState() },
            onDisconnect = {},
            onRequestToken = {},
            onToggleArm = {},
            onOpenReference = {},
            onCenter = {},
            onSpeedChange = {},
            onRecallPreset = {},
            onEditPreset = {},
            onStop = {},
            onJog = {},
            onNudge = {},
        )
    }
}

@Preview(name = "Remote Armed Light", showBackground = true)
@Composable
private fun RemoteArmedLightPreview() {
    RemotePreviewHost(
        darkTheme = false,
        sessionState = SessionState(
            link = Link.Online,
            owned = true,
            device = previewDeviceState(armed = true, referenced = true),
        ),
    )
}

@Preview(name = "Remote Armed Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun RemoteArmedDarkPreview() {
    RemotePreviewHost(
        darkTheme = true,
        sessionState = SessionState(
            link = Link.Online,
            owned = true,
            device = previewDeviceState(armed = true, referenced = true),
        ),
    )
}

@Preview(name = "Remote STOP Latched Light", showBackground = true)
@Composable
private fun RemoteStoppedLightPreview() {
    RemotePreviewHost(
        darkTheme = false,
        sessionState = SessionState(
            link = Link.Online,
            owned = true,
            device = previewDeviceState(armed = true, referenced = true, stopped = true, fault = "timing_fault"),
        ),
    )
}

@Preview(name = "Remote STOP Latched Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun RemoteStoppedDarkPreview() {
    RemotePreviewHost(
        darkTheme = true,
        sessionState = SessionState(
            link = Link.Online,
            owned = true,
            device = previewDeviceState(armed = true, referenced = true, stopped = true, fault = "timing_fault"),
        ),
    )
}

@Preview(name = "Remote Unauthorized Light", showBackground = true)
@Composable
private fun RemoteUnauthorizedLightPreview() {
    RemotePreviewHost(
        darkTheme = false,
        sessionState = SessionState(link = Link.Unauthorized),
    )
}

@Preview(name = "Remote Unauthorized Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun RemoteUnauthorizedDarkPreview() {
    RemotePreviewHost(
        darkTheme = true,
        sessionState = SessionState(link = Link.Unauthorized),
    )
}

@Preview(name = "Remote Wide Landscape", showBackground = true, widthDp = 840, heightDp = 420)
@Composable
private fun RemoteWideLandscapePreview() {
    RemotePreviewHost(
        darkTheme = true,
        sessionState = SessionState(
            link = Link.Online,
            owned = true,
            device = previewDeviceState(armed = true, referenced = true),
        ),
    )
}
