package dev.camx.remote.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.PRESET_NAME_MAX
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.isValidPresetName
import java.util.Locale

@Composable
fun TokenDialog(device: FoundDevice, onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    var token by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("API token for ${device.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Enter the API_TOKEN set in the camera's firmware. It is stored on this phone only.")
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it.trim() },
                    label = { Text("API token") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (token.isNotEmpty()) onSubmit(token) }),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSubmit(token) }, enabled = token.isNotEmpty()) { Text("Connect") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        shape = MaterialTheme.shapes.extraLarge,
    )
}

/** Reference: the user aligns the head by hand, then confirms the angles it really points at. */
@Composable
fun ReferenceDialog(device: DeviceState, onDismiss: () -> Unit, onConfirm: (Double, Double) -> Unit) {
    var pan by rememberSaveable { mutableStateOf("0") }
    var tilt by rememberSaveable { mutableStateOf("0") }
    val panValue = pan.replace(',', '.').toDoubleOrNull()?.takeIf { it in device.pan.minimum..device.pan.maximum }
    val tiltValue = tilt.replace(',', '.').toDoubleOrNull()?.takeIf { it in device.tilt.minimum..device.tilt.maximum }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set reference") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "1. With the motors released, turn the head by hand to a known position, usually straight ahead and level.\n" +
                        "2. Enter the angles it points at now. The camera trusts these numbers; nothing is measured.",
                )
                val pose = device.lastPose
                if (pose.valid) {
                    AssistChip(
                        onClick = { pan = fmt(pose.pan); tilt = fmt(pose.tilt) },
                        label = { Text("Use last rest pose ${formatDegrees(pose.pan)} / ${formatDegrees(pose.tilt)}") },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AngleField("Pan °", pan, panValue != null, device.pan.minimum, device.pan.maximum, { pan = it }, Modifier.weight(1f))
                    AngleField("Tilt °", tilt, tiltValue != null, device.tilt.minimum, device.tilt.maximum, { tilt = it }, Modifier.weight(1f))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (panValue != null && tiltValue != null) onConfirm(panValue, tiltValue) },
                enabled = panValue != null && tiltValue != null,
            ) { Text("Head is aligned") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        shape = MaterialTheme.shapes.extraLarge,
    )
}

@Composable
private fun AngleField(
    label: String, value: String, valid: Boolean, min: Double, max: Double,
    onChange: (String) -> Unit, modifier: Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        isError = !valid,
        supportingText = { Text("${formatDegrees(min, 0)} … ${formatDegrees(max, 0)}") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        shape = MaterialTheme.shapes.large,
        modifier = modifier,
    )
}

/** Long-press on a preset: save the present pose under a name, or clear the slot. */
@Composable
fun PresetDialog(
    slot: Int, preset: Preset, canSave: Boolean,
    onSave: (String) -> Unit, onClear: () -> Unit, onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(preset.name) }
    val nameOk = isValidPresetName(name)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Preset ${slot + 1}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (canSave) "Save where the head points now."
                    else "To save, the head must be referenced and at rest.",
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(PRESET_NAME_MAX) },
                    label = { Text("Name (optional)") },
                    singleLine = true,
                    isError = !nameOk,
                    supportingText = { Text("Up to $PRESET_NAME_MAX characters, no quotes or backslashes") },
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name.trim()) }, enabled = canSave && nameOk) { Text("Save current pose") }
        },
        dismissButton = {
            Row {
                if (preset.valid) TextButton(onClick = onClear) { Text("Clear") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
        shape = MaterialTheme.shapes.extraLarge,
    )
}

private fun fmt(value: Double) = String.format(Locale.US, "%.2f", value)
