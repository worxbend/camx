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
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.camx.remote.protocol.JogVector
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.isValidPresetSlot

private val WIDE_LAYOUT_MIN_WIDTH = 600.dp
private val TALL_WIDE_MIN_WIDTH = 720.dp
private val TALL_WIDE_MIN_HEIGHT = 680.dp
private val COMPACT_CONTROLS_PANEL_WIDTH = 320.dp
private val BODY_HORIZONTAL_PADDING = 20.dp
private val WIDE_PANE_SPACING = 20.dp
private const val LEFT_PANE_WIDTH_WEIGHT = 0.45f
private const val RIGHT_PANE_WIDTH_WEIGHT = 0.55f
private val MAX_JOG_PAD_SIZE = 340.dp
private val PROGRESS_BAR_HEIGHT = 2.dp
private val TightPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)

private const val DIALOG_TAG_REFERENCE = "reference"
private const val DIALOG_TAG_PRESET = "preset"

@Immutable
internal data class RemoteLayoutSpec(
    val isWide: Boolean,
    val readoutInLeftPane: Boolean,
    val presetColumns: Int,
    val wrapControlButtons: Boolean,
)

internal fun isWideRemoteWidth(widthDp: Dp): Boolean =
    widthDp.value.isFinite() && widthDp >= WIDE_LAYOUT_MIN_WIDTH

internal fun resolveRemoteLayout(
    widthDp: Dp,
    heightDp: Dp,
    fontScale: Float,
    horizontalInsetsDp: Dp = 0.dp,
): RemoteLayoutSpec {
    val isWide = isWideRemoteWidth(widthDp)
    val effectiveWidthDp = if (widthDp.value.isFinite() && horizontalInsetsDp.value.isFinite()) {
        (widthDp - horizontalInsetsDp.coerceAtLeast(0.dp)).coerceAtLeast(0.dp)
    } else {
        Dp.Unspecified
    }
    val panelWidthDp = resolveControlPanelWidth(effectiveWidthDp = effectiveWidthDp, isWide = isWide)
    // Keep the readout in the scrollable right pane unless the left pane is large enough not to crush JogPad.
    val readoutInLeftPane = isWide &&
        widthDp >= TALL_WIDE_MIN_WIDTH &&
        heightDp.value.isFinite() &&
        heightDp >= TALL_WIDE_MIN_HEIGHT &&
        fontScale.isFinite() &&
        fontScale < LARGE_FONT_SCALE_THRESHOLD
    // One-row labels ("Reference") grow with the font, so the room they need scales with it too: without that,
    // 1.1-1.29 font scales ellipsize the label on 360 dp phones. From LARGE_FONT_SCALE_THRESHOLD up, always wrap.
    val wrapControlButtons = !panelWidthDp.value.isFinite() ||
        !fontScale.isFinite() ||
        fontScale >= LARGE_FONT_SCALE_THRESHOLD ||
        panelWidthDp < COMPACT_CONTROLS_PANEL_WIDTH * fontScale.coerceAtLeast(1f)
    return RemoteLayoutSpec(
        isWide = isWide,
        readoutInLeftPane = readoutInLeftPane,
        presetColumns = resolvePresetColumnsForPanel(panelWidthDp = panelWidthDp, fontScale = fontScale),
        wrapControlButtons = wrapControlButtons,
    )
}

private fun resolveControlPanelWidth(effectiveWidthDp: Dp, isWide: Boolean): Dp = when {
    !effectiveWidthDp.value.isFinite() -> Dp.Unspecified
    isWide -> ((effectiveWidthDp - BODY_HORIZONTAL_PADDING * 2 - WIDE_PANE_SPACING) * RIGHT_PANE_WIDTH_WEIGHT)
        .coerceAtLeast(0.dp)
    else -> (effectiveWidthDp - BODY_HORIZONTAL_PADDING * 2).coerceAtLeast(0.dp)
}

@Immutable
internal sealed interface RemoteContentAction {
    data object OpenReference : RemoteContentAction
    data class EditPreset(val slot: Int) : RemoteContentAction
}

@Immutable
internal sealed interface RemoteAction : RemoteContentAction {
    data object Disconnect : RemoteAction
    data object RequestToken : RemoteAction
    data object Arm : RemoteAction
    data object Disarm : RemoteAction
    data class SetReference(val pan: Double, val tilt: Double) : RemoteAction
    data object Center : RemoteAction
    data class SetSpeed(val speed: Double) : RemoteAction
    data class RecallPreset(val slot: Int) : RemoteAction
    data class SavePreset(val slot: Int, val name: String) : RemoteAction
    data class ClearPreset(val slot: Int) : RemoteAction
    data object Stop : RemoteAction
    data class Jog(val vector: JogVector) : RemoteAction
    data class Nudge(val vector: JogVector) : RemoteAction
}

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
                ?.takeIf(::isValidPresetSlot)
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
    // Keying on isActive synchronously clears modal state on exit transitions without a coroutine effect.
    var activeDialog by rememberSaveable(
        routeState.device.key,
        isActive,
        stateSaver = RemoteDialogSaver,
    ) {
        mutableStateOf<RemoteDialog?>(null)
    }

    RemoteContent(
        uiModel = uiModel,
        snackbarHostState = snackbarHostState,
        onAction = { action ->
            if (!isActive) return@RemoteContent
            when (action) {
                RemoteContentAction.OpenReference -> activeDialog = RemoteDialog.Reference
                is RemoteContentAction.EditPreset -> activeDialog = RemoteDialog.Preset(action.slot)
                is RemoteAction -> onAction(action)
            }
        },
    )

    if (!isActive) return
    when (val dialog = activeDialog) {
        null -> Unit
        RemoteDialog.Reference -> routeState.referenceDialog?.let { reference ->
            ReferenceDialog(
                panLimits = reference.panLimits,
                tiltLimits = reference.tiltLimits,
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
    onAction: (RemoteContentAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Read container dimensions directly instead of BoxWithConstraints to avoid extra subcomposition.
    val containerSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val widthDp = with(density) { containerSize.width.toDp() }
    val heightDp = with(density) { containerSize.height.toDp() }
    val fontScale = density.fontScale
    // Hoist narrow slices so telemetry updates do not invalidate Scaffold's topBar/bottomBar slots.
    val topBarState = uiModel.topBar
    val isWideLayout = isWideRemoteWidth(widthDp)

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets.displayCutout),
        snackbarHost = {
            // Wide layouts have no bottom bar to lift the snackbar above, so WideRemoteBody hosts it over the
            // controls pane: a snackbar here would cover (and swallow taps on) the left pane's STOP button.
            if (!isWideLayout) {
                snackbarHostState?.let { hostState ->
                    SnackbarHost(hostState)
                }
            }
        },
        topBar = {
            RemoteTopBar(
                state = topBarState,
                onDisconnect = { onAction(RemoteAction.Disconnect) },
            )
        },
        bottomBar = {
            if (!isWideLayout) {
                StopBar(onStop = { onAction(RemoteAction.Stop) })
            }
        },
    ) { padding ->
        val horizontalInsetsDp =
            padding.calculateStartPadding(layoutDirection) + padding.calculateEndPadding(layoutDirection)
        val layout = resolveRemoteLayout(
            widthDp = widthDp,
            heightDp = heightDp,
            fontScale = fontScale,
            horizontalInsetsDp = horizontalInsetsDp,
        )
        if (layout.isWide) {
            WideRemoteBody(
                uiModel = uiModel,
                layout = layout,
                snackbarHostState = snackbarHostState,
                onAction = onAction,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            )
        } else {
            CompactRemoteBody(
                uiModel = uiModel,
                layout = layout,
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
    layout: RemoteLayoutSpec,
    onAction: (RemoteContentAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val jogPadState = uiModel.jogPad
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = BODY_HORIZONTAL_PADDING, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RemoteControlPanels(
            uiModel = uiModel,
            layout = layout,
            onAction = onAction,
            jogPadSlot = {
                JogPad(
                    enabled = jogPadState.canJog,
                    disabledHint = jogPadState.jogHint,
                    onJog = { onAction(RemoteAction.Jog(it)) },
                    onNudge = { onAction(RemoteAction.Nudge(it)) },
                    modifier = Modifier
                        .widthIn(max = MAX_JOG_PAD_SIZE)
                        .fillMaxWidth(),
                )
            },
        )
    }
}

@Composable
private fun WideRemoteBody(
    uiModel: RemoteUiModel,
    layout: RemoteLayoutSpec,
    snackbarHostState: SnackbarHostState?,
    onAction: (RemoteContentAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(horizontal = BODY_HORIZONTAL_PADDING, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(WIDE_PANE_SPACING),
    ) {
        Column(
            modifier = Modifier
                .weight(LEFT_PANE_WIDTH_WEIGHT)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (layout.readoutInLeftPane) {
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
                    showDisabledHint = false,
                )
                // A landscape phone pad is height-bound (about 160 dp), which clipped the recovery steps at larger
                // fonts; the hint takes the pane's width instead. The pad's state description still reads it out.
                if (!uiModel.jogPad.canJog && uiModel.jogPad.jogHint.isNotEmpty()) {
                    JogPadDisabledHint(
                        hint = uiModel.jogPad.jogHint,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .widthIn(max = MAX_JOG_PAD_SIZE)
                            .clearAndSetSemantics {},
                    )
                }
            }
            StopButton(
                onStop = { onAction(RemoteAction.Stop) },
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        Box(
            modifier = Modifier
                .weight(RIGHT_PANE_WIDTH_WEIGHT)
                .fillMaxHeight(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                RemoteControlPanels(
                    uiModel = uiModel,
                    layout = layout,
                    onAction = onAction,
                )
            }
            snackbarHostState?.let { hostState ->
                SnackbarHost(hostState, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

@Composable
private fun RemoteControlPanels(
    uiModel: RemoteUiModel,
    layout: RemoteLayoutSpec,
    onAction: (RemoteContentAction) -> Unit,
    jogPadSlot: (@Composable () -> Unit)? = null,
) {
    if (uiModel.showUnauthorizedBanner) {
        UnauthorizedCard(onRequestToken = { onAction(RemoteAction.RequestToken) })
    }
    StatusRow(state = uiModel.statusRow)
    if (!layout.readoutInLeftPane) {
        ReadoutCard(state = uiModel.readout)
    }
    jogPadSlot?.invoke()
    ControlsCard(
        state = uiModel.controls,
        wrapButtons = layout.wrapControlButtons,
        onAction = onAction,
    )
    PresetsCard(
        state = uiModel.presets,
        presetColumns = layout.presetColumns,
        onRecall = { onAction(RemoteAction.RecallPreset(it)) },
        onEdit = { onAction(RemoteContentAction.EditPreset(it)) },
    )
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
    wrapButtons: Boolean,
    onAction: (RemoteContentAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionCard(modifier) {
        if (wrapButtons) {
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
    onAction: (RemoteContentAction) -> Unit,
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
        onClick = { onAction(RemoteContentAction.OpenReference) },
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
private fun PresetsCard(
    state: PresetsUiState,
    presetColumns: Int,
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
            columns = presetColumns,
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
