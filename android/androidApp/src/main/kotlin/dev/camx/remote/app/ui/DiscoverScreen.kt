package dev.camx.remote.app.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.camx.remote.app.CamxViewModel
import dev.camx.remote.discovery.FoundDevice
import kotlinx.coroutines.delay

@Composable
fun DiscoverScreen(vm: CamxViewModel) {
    LifecycleStartEffect(Unit) {
        vm.startDiscovery()
        onStopOrDispose { vm.stopDiscovery() }
    }
    val devices by vm.devices.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(vm.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = vm.now()
            delay(500)
        }
    }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp, end = 20.dp,
                top = padding.calculateTopPadding() + 28.dp,
                bottom = padding.calculateBottomPadding() + 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column(Modifier.padding(horizontal = 4.dp)) {
                    Text("CAMX Remote", style = MaterialTheme.typography.displaySmall, modifier = Modifier.semantics { heading() })
                    Text(
                        "Pan/tilt heads on this Wi-Fi",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item { SearchingHeader(count = devices.count { !it.isManual }) }
            items(devices, key = { it.key }) { device ->
                DeviceCard(
                    device, now,
                    onClick = { vm.connect(device) },
                    onForget = { vm.forget(device) },
                    modifier = Modifier.animateItem(),
                )
            }
            vm.discoveryError?.let { error ->
                item {
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
            item { ManualAddCard(onAdd = vm::addManual) }
        }
    }
}

@Composable
private fun SearchingHeader(count: Int) {
    val transition = rememberInfiniteTransition(label = "search")
    val phase by transition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2_400, easing = LinearEasing), RepeatMode.Restart),
        label = "pulse",
    )
    val accent = MaterialTheme.colorScheme.primary
    val status = when (count) {
        0 -> "Searching for cameras…"
        1 -> "1 camera found"
        else -> "$count cameras found"
    }
    SectionCard(Modifier.animateContentSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(72.dp)) {
                val maxR = size.minDimension / 2
                for (i in 0 until 3) {
                    val p = (phase + i / 3f) % 1f
                    drawCircle(accent.copy(alpha = (1f - p) * 0.55f), radius = maxR * p, style = Stroke(2.dp.toPx()))
                }
                drawCircle(ChampagneGradient, radius = maxR * 0.18f, center = Offset(size.width / 2, size.height / 2))
            }
            Spacer(Modifier.width(18.dp))
            Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                Text(status, style = MaterialTheme.typography.titleLarge)
                Text(
                    "Listening for beacons. Phone and camera must share a network.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DeviceCard(
    device: FoundDevice,
    now: Long,
    onClick: () -> Unit,
    onForget: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val age = device.lastSeenMs?.let { now - it }
    val (freshness, tone) = when {
        age == null || age < 2_500 -> "Live" to Tone.Good
        else -> "Signal fading" to Tone.Warn
    }
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        tonalElevation = 1.dp,
    ) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(48.dp)) {
                drawCircle(ChampagneGradient)
                drawCircle(Color(0xFF16171A), radius = size.minDimension * 0.3f)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(device.name, style = MaterialTheme.typography.titleMedium)
                val origin = if (device.isManual) "saved, added by IP" else device.firmware
                val detail = listOf(device.host + if (device.port != 80) ":${device.port}" else "", origin)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (device.isManual) {
                TextButton(onClick = onForget, modifier = Modifier.semantics { contentDescription = "Forget ${device.name}" }) {
                    Text("Forget")
                }
            } else {
                StatusPill(freshness, tone, Modifier.semantics { contentDescription = freshness })
            }
        }
    }
}

@Composable
private fun ManualAddCard(onAdd: (String) -> Boolean) {
    var text by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf(false) }
    val submit = { error = !onAdd(text) }
    SectionCard {
        Text("Add by IP", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(
            "For networks that block broadcasts. Find the address in your router or the camera's serial log.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = text,
            onValueChange = { text = it; error = false },
            label = { Text("IP address, e.g. 192.168.1.40") },
            singleLine = true,
            isError = error,
            supportingText = if (error) { { Text("Enter an IPv4 address, optionally with :port") } } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { submit() }),
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(),
        )
        GradientButton("Connect", onClick = submit, enabled = text.isNotBlank(), modifier = Modifier.fillMaxWidth())
    }
}
