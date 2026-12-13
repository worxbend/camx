package dev.camx.remote.app.ui

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.camx.remote.client.API_TOKEN_MAX_BYTES
import dev.camx.remote.client.isValidApiToken
import dev.camx.remote.discovery.DEFAULT_HTTP_PORT
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.PRESET_NAME_MAX
import dev.camx.remote.protocol.Pose
import dev.camx.remote.protocol.Preset
import dev.camx.remote.protocol.isValidPresetName

@Composable
fun TokenDialog(device: FoundDevice, onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    // Keep plaintext API tokens in memory only so they are never serialized into savedInstanceState.
    var token by remember(device.key) { mutableStateOf("") }
    val tokenValid = isValidApiToken(token)
    val showError = token.isNotEmpty() && !tokenValid
    val errorText = "Use printable ASCII without spaces (max $API_TOKEN_MAX_BYTES characters)."

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("API token for ${device.name}") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Enter the API_TOKEN set in the camera's firmware. It is stored on this phone only.")
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it.trim() },
                    label = { Text("API token") },
                    singleLine = true,
                    isError = showError,
                    supportingText = if (showError) {
                        { Text(errorText) }
                    } else {
                        null
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { if (tokenValid) onSubmit(token) }),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { if (showError) error(errorText) },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(token) }, enabled = tokenValid) {
                Text("Connect")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        shape = MaterialTheme.shapes.extraLarge,
        // Block screenshots and recents thumbnails while the plaintext API token is entered.
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    )
}

/** Reference: the user aligns the head by hand, then confirms the angles it really points at. */
@Composable
fun ReferenceDialog(
    panAxis: Axis,
    tiltAxis: Axis,
    lastPose: Pose,
    onDismiss: () -> Unit,
    onConfirm: (Double, Double) -> Unit,
) {
    var pan by rememberSaveable { mutableStateOf("0") }
    var tilt by rememberSaveable { mutableStateOf("0") }
    val panValue = parseAngleInRange(pan, panAxis.minimum, panAxis.maximum)
    val tiltValue = parseAngleInRange(tilt, tiltAxis.minimum, tiltAxis.maximum)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set reference") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "1. With the motors released, turn the head by hand to a known position, usually straight ahead and level.\n" +
                        "2. Enter the angles it points at now. The camera trusts these numbers; nothing is measured.",
                )
                if (lastPose.valid) {
                    AssistChip(
                        onClick = {
                            pan = formatAngleInput(lastPose.pan)
                            tilt = formatAngleInput(lastPose.tilt)
                        },
                        label = { Text("Use last rest pose ${formatDegrees(lastPose.pan)} / ${formatDegrees(lastPose.tilt)}") },
                    )
                }
                AngleField(
                    label = "Pan °",
                    value = pan,
                    axis = panAxis,
                    onChange = { pan = it },
                    modifier = Modifier.fillMaxWidth(),
                )
                AngleField(
                    label = "Tilt °",
                    value = tilt,
                    axis = tiltAxis,
                    onChange = { tilt = it },
                    modifier = Modifier.fillMaxWidth(),
                )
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
    label: String,
    value: String,
    axis: Axis,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val valid = parseAngleInRange(value, axis.minimum, axis.maximum) != null
    val rangeText = "${formatDegrees(axis.minimum, 0)} … ${formatDegrees(axis.maximum, 0)}"
    val errorText = "Enter a number from $rangeText"

    OutlinedTextField(
        value = value,
        onValueChange = { onChange(filterSignedDecimalInput(it)) },
        label = { Text(label) },
        singleLine = true,
        isError = !valid,
        supportingText = { Text(if (valid) rangeText else errorText) },
        trailingIcon = {
            IconButton(
                onClick = { onChange(toggleAngleSign(value)) },
                modifier = Modifier
                    .size(48.dp)
                    .semantics { contentDescription = "Toggle sign for $label" },
            ) {
                Text("±", style = MaterialTheme.typography.titleMedium)
            }
        },
        // KeyboardType.Decimal omits the minus key on several Android IMEs; filter Text input instead.
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        shape = MaterialTheme.shapes.large,
        modifier = modifier.semantics { if (!valid) error(errorText) },
    )
}

/** Long-press on a preset: save the present pose under a name, or clear the slot. */
@Composable
fun PresetDialog(
    slot: Int,
    preset: Preset,
    canSave: Boolean,
    supportsV11: Boolean,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
    canClear: Boolean = supportsV11,
) {
    var name by rememberSaveable(slot) { mutableStateOf(preset.name.take(PRESET_NAME_MAX)) }
    val nameOk = isValidPresetName(name)
    val saveEnabled = supportsV11 && canSave && nameOk
    val helperText = "Up to $PRESET_NAME_MAX characters, no quotes or backslashes"
    val errorText = "Use up to $PRESET_NAME_MAX printable ASCII characters without quotes or backslashes."
    val guidance = when {
        !supportsV11 -> "Firmware 1.1.0 or newer is required to save or clear presets."
        canSave -> "Save where the head points now."
        else -> "To save, the head must be referenced and at rest."
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Preset ${slot + 1}") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(guidance)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(PRESET_NAME_MAX) },
                    label = { Text("Name (optional)") },
                    enabled = supportsV11,
                    singleLine = true,
                    isError = !nameOk,
                    supportingText = { Text(if (nameOk) helperText else errorText) },
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { if (saveEnabled) onSave(name.trim()) }),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { if (!nameOk) error(errorText) },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name.trim()) }, enabled = saveEnabled) {
                Text("Save current pose")
            }
        },
        dismissButton = {
            Row {
                if (preset.valid && canClear) {
                    TextButton(onClick = onClear) { Text("Clear") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
        shape = MaterialTheme.shapes.extraLarge,
    )
}

/** Keeps digits, one leading sign, and at most one decimal separator so signed angles work on any IME. */
internal fun filterSignedDecimalInput(raw: String): String {
    val filtered = StringBuilder(raw.length)
    var hasDecimal = false
    for (ch in raw) {
        when {
            ch in '0'..'9' -> filtered.append(ch)
            (ch == '-' || ch == UNICODE_MINUS) && filtered.isEmpty() -> filtered.append('-')
            ch == '+' && filtered.isEmpty() -> filtered.append('+')
            (ch == '.' || ch == ',') && !hasDecimal -> {
                hasDecimal = true
                filtered.append(ch)
            }
        }
    }
    return filtered.toString()
}

/** Toggles the leading sign of an editable angle string. */
internal fun toggleAngleSign(raw: String): String {
    val trimmed = raw.trim()
    return when {
        trimmed.startsWith('-') || trimmed.startsWith(UNICODE_MINUS) -> trimmed.substring(1)
        trimmed.startsWith('+') -> "-${trimmed.substring(1)}"
        else -> "-$trimmed"
    }
}

@Preview(name = "TokenDialog Light", showBackground = true)
@Preview(name = "TokenDialog Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TokenDialogPreview() {
    CamxTheme {
        Surface {
            TokenDialog(
                device = FoundDevice(
                    key = "a1b2c30de5f6",
                    name = "camx-studio",
                    host = "192.168.1.40",
                    port = DEFAULT_HTTP_PORT,
                    firmware = "camx-mini-1.3.0",
                    lastSeenMs = 1_000L,
                ),
                onDismiss = {},
                onSubmit = {},
            )
        }
    }
}

@Preview(name = "ReferenceDialog Light", showBackground = true)
@Preview(name = "ReferenceDialog Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ReferenceDialogPreview() {
    CamxTheme {
        Surface {
            ReferenceDialog(
                panAxis = Axis(degrees = 12.5, minimum = -170.0, maximum = 170.0, speed = 60.0),
                tiltAxis = Axis(degrees = -4.0, minimum = -30.0, maximum = 50.0, speed = 40.0),
                lastPose = Pose(valid = true, pan = 12.5, tilt = -4.0),
                onDismiss = {},
                onConfirm = { _, _ -> },
            )
        }
    }
}

@Preview(name = "PresetDialog Light", showBackground = true)
@Preview(name = "PresetDialog Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PresetDialogPreview() {
    CamxTheme {
        Surface {
            PresetDialog(
                slot = 1,
                preset = Preset(valid = true, pan = -45.0, tilt = 10.0, name = "Desk"),
                canSave = true,
                supportsV11 = true,
                onSave = {},
                onClear = {},
                onDismiss = {},
            )
        }
    }
}
