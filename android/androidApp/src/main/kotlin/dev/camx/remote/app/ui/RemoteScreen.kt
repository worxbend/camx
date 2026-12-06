package dev.camx.remote.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.camx.remote.app.CamxViewModel
import dev.camx.remote.app.Connection
import dev.camx.remote.protocol.Command
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.session.Link
import dev.camx.remote.session.SessionState
import kotlin.math.roundToInt

// Mechanical envelope of the CAMX Mini; the live limits come from the device state.
private const val PAN_LIMIT = 170.0
private const val TILT_MIN = -30.0
private const val TILT_MAX = 50.0

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteScreen(vm: CamxViewModel, connection: Connection) {
    val ui by connection.session.state.collectAsStateWithLifecycle()
    val device = ui.device
    val snackbar = remember { SnackbarHostState() }
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var presetSlot by rememberSaveable { mutableStateOf<Int?>(null) }

    LaunchedEffect(ui.notice?.id) { ui.notice?.let { snackbar.showSnackbar(it.text) } }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Column {
                CenterAlignedTopAppBar(
                    title = {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(connection.device.name, style = MaterialTheme.typography.titleMedium)
                            Text(
                                "${connection.device.host} · ${linkLabel(ui.link)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = vm::disconnect) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to cameras")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                )
                if (ui.pendingOp != null || ui.link == Link.Connecting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                }
            }
        },
        bottomBar = { StopBar(onStop = vm::stop) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (ui.link == Link.Unauthorized) {
                SectionCard {
                    Text("Wrong API token", style = MaterialTheme.typography.titleMedium)
                    Text("The camera refused the stored token.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    GradientButton("Enter token", onClick = { vm.requestToken(connection.device) }, modifier = Modifier.fillMaxWidth())
                }
            }
            StatusRow(ui)
            ReadoutCard(device)
            JogPad(
                enabled = canJog(ui),
                disabledHint = jogHint(ui),
                onJog = vm::jog,
                onNudge = vm::nudge,
                modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth(),
            )
            ControlsCard(
                ui = ui,
                onArm = { vm.send(if (device?.armed == true) Command.Disarm else Command.Arm) },
                onReference = { dialog = "reference" },
                onCenter = { vm.send(Command.Center) },
                onSpeed = { vm.send(Command.Motion(it)) },
            )
            SectionCard {
                Text("Presets", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                Text(
                    "Tap to recall · hold to save or clear",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PresetGrid(
                    presets = device?.presets.orEmpty(),
                    onRecall = { slot ->
                        if (device?.presets?.getOrNull(slot)?.valid == true) vm.send(Command.PresetMove(slot)) else presetSlot = slot
                    },
                    onEdit = { presetSlot = it },
                )
            }
        }
    }

    if (dialog == "reference" && device != null) {
        ReferenceDialog(
            device = device,
            onDismiss = { dialog = null },
            onConfirm = { pan, tilt ->
                dialog = null
                vm.send(Command.Reference(pan, tilt))
            },
        )
    }
    presetSlot?.let { slot ->
        if (device != null) {
            PresetDialog(
                slot = slot,
                preset = device.presets.getOrNull(slot) ?: dev.camx.remote.protocol.Preset(),
                canSave = device.referenced && !device.moving && !device.jogging,
                onSave = { name -> presetSlot = null; vm.send(Command.PresetSave(slot, name)) },
                onClear = { presetSlot = null; vm.send(Command.PresetClear(slot)) },
                onDismiss = { presetSlot = null },
            )
        }
    }
}

private fun linkLabel(link: Link) = when (link) {
    Link.Connecting -> "Connecting"
    Link.Online -> "Online"
    Link.Offline -> "Offline"
    Link.Unauthorized -> "Token refused"
}

private fun canJog(ui: SessionState) =
    ui.link == Link.Online && ui.owned && ui.device?.let { it.armed && !it.stopped } == true

private fun jogHint(ui: SessionState): String {
    val d = ui.device ?: return when (ui.link) {
        Link.Unauthorized -> "Enter the API token to connect"
        Link.Offline -> "Camera offline"
        else -> "Connecting…"
    }
    return when {
        ui.link != Link.Online -> "Camera offline"
        d.stopped && d.fault == "timing_fault" ->
            "Timing fault: position lost.\nDisarm, turn the head to a known pose,\nthen set the reference."
        d.stopped -> "STOP latched.\nDisarm, then set the reference."
        !d.referenced -> "Set the reference to begin"
        !d.armed -> "Arm the motors to move"
        !ui.owned -> "Armed by another session.\nDisarm, then arm here."
        else -> ""
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusRow(ui: SessionState) {
    val d = ui.device ?: return
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusPill(if (d.armed) "Armed" else "Released", if (d.armed) Tone.Good else Tone.Neutral)
        StatusPill(if (d.referenced) "Referenced" else "No reference", if (d.referenced) Tone.Good else Tone.Warn)
        when {
            d.stopped -> StatusPill("STOP latched", Tone.Bad)
            d.moving -> StatusPill(if (d.eta > 0.05) "Moving · ${"%.1f".format(d.eta)} s" else "Moving", Tone.Good)
            else -> StatusPill("At rest", Tone.Neutral)
        }
        if (d.hasFault) StatusPill("Fault: ${d.fault.replace('_', ' ')}", Tone.Bad)
        if (!d.storageOk) StatusPill("Storage error", Tone.Bad)
        if (d.settingsDirty) StatusPill("Unsaved until release", Tone.Warn)
    }
}

@Composable
private fun ReadoutCard(device: DeviceState?) {
    SectionCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            AngleDial("Pan", device?.pan?.degrees?.takeIf { device.referenced }, device?.pan?.minimum ?: -PAN_LIMIT, device?.pan?.maximum ?: PAN_LIMIT)
            AngleDial("Tilt", device?.tilt?.degrees?.takeIf { device.referenced }, device?.tilt?.minimum ?: TILT_MIN, device?.tilt?.maximum ?: TILT_MAX)
        }
        Text(
            if (device?.referenced == true) "Open-loop estimate from the last reference."
            else "Position unknown until referenced.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

@Composable
private fun ControlsCard(
    ui: SessionState,
    onArm: () -> Unit,
    onReference: () -> Unit,
    onCenter: () -> Unit,
    onSpeed: (Double) -> Unit,
) {
    val d = ui.device
    val online = ui.link == Link.Online && d != null
    SectionCard {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (d?.armed == true) {
                FilledTonalButton(onClick = onArm, enabled = online, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text("Disarm") }
            } else {
                GradientButton(
                    "Arm",
                    onClick = onArm,
                    enabled = online && d.referenced && !d.stopped,
                    modifier = Modifier.weight(1f),
                )
            }
            OutlinedButton(
                onClick = onReference,
                enabled = online && d.armed != true,
                contentPadding = TightPadding,
                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            ) { Text("Reference", maxLines = 1, softWrap = false) }
            OutlinedButton(
                onClick = onCenter,
                enabled = online && ui.owned && d.armed && !d.moving && !d.stopped,
                contentPadding = TightPadding,
                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            ) { Text("Center", maxLines = 1, softWrap = false) }
        }
        SpeedSlider(d?.motion?.speed ?: 1.0, d?.pan?.speed ?: 0.0, d?.tilt?.speed ?: 0.0, enabled = online, onSpeed = onSpeed)
    }
}

@Composable
private fun SpeedSlider(deviceSpeed: Double, panMax: Double, tiltMax: Double, enabled: Boolean, onSpeed: (Double) -> Unit) {
    var dragging by remember { mutableStateOf(false) }
    var value by remember { mutableFloatStateOf(deviceSpeed.toFloat()) }
    LaunchedEffect(deviceSpeed) { if (!dragging) value = deviceSpeed.toFloat() }
    val percent = (value * 100).roundToInt()
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Speed", style = MaterialTheme.typography.titleSmall)
            Text("$percent %", style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.primary)
        }
        if (panMax > 0 && tiltMax > 0) {
            Text(
                "Full pad: pan ${degPerSecond(panMax * value)} · tilt ${degPerSecond(tiltMax * value)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = value,
            onValueChange = { dragging = true; value = it },
            onValueChangeFinished = {
                dragging = false
                onSpeed(((value * 20).roundToInt() / 20.0).coerceIn(0.05, 1.0))
            },
            valueRange = 0.05f..1f,
            steps = 18,
            enabled = enabled,
            modifier = Modifier.semantics {
                contentDescription = "Motion speed"
                stateDescription = "$percent percent"
            },
        )
    }
}

private fun degPerSecond(value: Double) = "${(value * 10).roundToInt() / 10.0}°/s"

@Composable
private fun StopBar(onStop: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        Button(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.Reject)
                onStop()
            },
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = StopRed, contentColor = Color.White),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .semantics { contentDescription = "Emergency stop" },
        ) {
            Text("STOP", style = MaterialTheme.typography.titleLarge)
        }
    }
}

private val TightPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
