package dev.camx.remote.app.ui

import android.content.res.Configuration
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.camx.remote.discovery.DEFAULT_HTTP_PORT
import dev.camx.remote.discovery.FoundDevice
import kotlinx.coroutines.delay

private const val FRESHNESS_TICK_MS = 500L
private const val SIGNAL_FADING_MS = 2_500L
private val MAX_CONTENT_WIDTH = 680.dp

private const val IP_ERROR_TEXT = "Enter an IPv4 address, optionally with :port"

private const val ITEM_HEADER = "header"
private const val ITEM_SEARCHING = "searching"
private const val ITEM_DEVICE = "device"
private const val ITEM_DISCOVERY_ERROR = "discovery_error"
private const val ITEM_MANUAL_ADD = "manual_add"

@Composable
fun DiscoverScreen(
    uiState: DiscoverUiState,
    now: () -> Long,
    snackbarHostState: SnackbarHostState?,
    onStartDiscovery: () -> Unit,
    onStopDiscovery: () -> Unit,
    onConnect: (FoundDevice) -> Unit,
    onForget: (FoundDevice) -> Unit,
    onAddManual: (String) -> Boolean,
    isActive: Boolean = true,
) {
    val latestStartDiscovery by rememberUpdatedState(onStartDiscovery)
    val latestStopDiscovery by rememberUpdatedState(onStopDiscovery)
    val latestNow by rememberUpdatedState(now)

    // Key on isActive so returning mid-crossfade (while still composed) restarts UDP discovery.
    LifecycleStartEffect(isActive) {
        if (isActive) {
            latestStartDiscovery()
        }
        onStopOrDispose {
            if (isActive) {
                latestStopDiscovery()
            }
        }
    }

    val hasBeaconDevices = remember(uiState.devices) { uiState.devices.any { !it.isManual } }
    val currentTimeMs = remember { mutableLongStateOf(latestNow()) }
    val nowProvider = remember(currentTimeMs) { { currentTimeMs.longValue } }
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(lifecycleOwner, isActive, hasBeaconDevices) {
        if (!isActive || !hasBeaconDevices) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                currentTimeMs.longValue = latestNow()
                delay(FRESHNESS_TICK_MS)
            }
        }
    }

    DiscoverContent(
        uiState = uiState,
        nowProvider = nowProvider,
        snackbarHostState = snackbarHostState,
        onConnect = onConnect,
        onForget = onForget,
        onAddManual = onAddManual,
    )
}

@Composable
fun DiscoverContent(
    uiState: DiscoverUiState,
    nowProvider: () -> Long,
    snackbarHostState: SnackbarHostState?,
    onConnect: (FoundDevice) -> Unit,
    onForget: (FoundDevice) -> Unit,
    onAddManual: (String) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val devices = uiState.devices
    val discoveryError = uiState.discoveryError
    val beaconCount = remember(devices) { devices.count { !it.isManual } }
    val layoutDirection = LocalLayoutDirection.current

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets.displayCutout),
        snackbarHost = {
            snackbarHostState?.let { hostState ->
                SnackbarHost(hostState, modifier = Modifier.imePadding())
            }
        },
    ) { padding ->
        val itemWidth = Modifier
            .widthIn(max = MAX_CONTENT_WIDTH)
            .fillMaxWidth()

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(padding)
                .imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
            contentPadding = PaddingValues(
                start = padding.calculateStartPadding(layoutDirection) + 20.dp,
                end = padding.calculateEndPadding(layoutDirection) + 20.dp,
                top = padding.calculateTopPadding() + 28.dp,
                bottom = padding.calculateBottomPadding() + 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = ITEM_HEADER, contentType = ITEM_HEADER) {
                Column(itemWidth.padding(horizontal = 4.dp)) {
                    Text(
                        "CAMX Remote",
                        style = MaterialTheme.typography.displaySmall,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "Pan/tilt heads on this Wi-Fi",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item(key = ITEM_SEARCHING, contentType = ITEM_SEARCHING) {
                SearchingHeader(
                    count = beaconCount,
                    isSearching = discoveryError == null,
                    modifier = itemWidth,
                )
            }
            items(
                items = devices,
                key = { "$ITEM_DEVICE:${it.key}" },
                contentType = { ITEM_DEVICE },
            ) { device ->
                DeviceCard(
                    device = device,
                    nowProvider = nowProvider,
                    onClick = { onConnect(device) },
                    onForget = { onForget(device) },
                    modifier = itemWidth.animateItem(),
                )
            }
            discoveryError?.let { error ->
                item(key = ITEM_DISCOVERY_ERROR, contentType = ITEM_DISCOVERY_ERROR) {
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = itemWidth.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }
            }
            item(key = ITEM_MANUAL_ADD, contentType = ITEM_MANUAL_ADD) {
                ManualAddCard(onAdd = onAddManual, modifier = itemWidth)
            }
        }
    }
}

@Composable
private fun SearchingHeader(
    count: Int,
    isSearching: Boolean,
    modifier: Modifier = Modifier,
) {
    val status = when {
        !isSearching -> "Discovery paused"
        count == 0 -> "Searching for cameras…"
        count == 1 -> "1 camera found"
        else -> "$count cameras found"
    }
    val subtitle = if (isSearching) {
        "Listening for beacons. Phone and camera must share a network."
    } else {
        "Broadcast discovery unavailable. Add the camera by IP below."
    }
    SectionCard(modifier.animateContentSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (isSearching) {
                SearchingPulse(accent = MaterialTheme.colorScheme.primary)
            } else {
                StaticRadarIcon(accent = MaterialTheme.colorScheme.outline)
            }
            Spacer(Modifier.width(18.dp))
            Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                Text(status, style = MaterialTheme.typography.titleLarge)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SearchingPulse(accent: Color) {
    val transition = rememberInfiniteTransition(label = "search")
    val phase = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2_400, easing = LinearEasing), RepeatMode.Restart),
        label = "pulse",
    )
    Spacer(
        Modifier
            .size(72.dp)
            .drawWithCache {
                val maxR = size.minDimension / 2f
                if (maxR <= 0f) return@drawWithCache onDrawBehind {}
                val centerOffset = Offset(size.width / 2f, size.height / 2f)
                val ringStroke = Stroke(2.dp.toPx())
                val dotRadius = maxR * 0.18f

                onDrawBehind {
                    val currentPhase = phase.value
                    for (i in 0 until 3) {
                        val p = (currentPhase + i / 3f) % 1f
                        drawCircle(
                            color = accent.copy(alpha = (1f - p) * 0.55f),
                            radius = maxR * p,
                            center = centerOffset,
                            style = ringStroke,
                        )
                    }
                    drawCircle(
                        brush = ChampagneGradient,
                        radius = dotRadius,
                        center = centerOffset,
                    )
                }
            },
    )
}

@Composable
private fun StaticRadarIcon(accent: Color) {
    Spacer(
        Modifier
            .size(72.dp)
            .drawWithCache {
                val maxR = size.minDimension / 2f
                if (maxR <= 0f) return@drawWithCache onDrawBehind {}
                val centerOffset = Offset(size.width / 2f, size.height / 2f)
                val ringStroke = Stroke(2.dp.toPx())
                val ringRadius = maxR * 0.65f
                val dotRadius = maxR * 0.18f

                onDrawBehind {
                    drawCircle(
                        color = accent.copy(alpha = 0.35f),
                        radius = ringRadius,
                        center = centerOffset,
                        style = ringStroke,
                    )
                    drawCircle(
                        color = accent.copy(alpha = 0.6f),
                        radius = dotRadius,
                        center = centerOffset,
                    )
                }
            },
    )
}

@Composable
private fun DeviceCard(
    device: FoundDevice,
    nowProvider: () -> Long,
    onClick: () -> Unit,
    onForget: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        tonalElevation = 1.dp,
    ) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(
                Modifier
                    .size(48.dp)
                    .drawWithCache {
                        val lensRadius = size.minDimension * 0.3f
                        onDrawBehind {
                            drawCircle(ChampagneGradient)
                            drawCircle(LensCenter, radius = lensRadius)
                        }
                    },
            )
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(device.name, style = MaterialTheme.typography.titleMedium)
                val origin = if (device.isManual) "saved, added by IP" else device.firmware
                val endpoint = if (device.port != DEFAULT_HTTP_PORT) "${device.host}:${device.port}" else device.host
                val detail = when {
                    endpoint.isEmpty() -> origin
                    origin.isEmpty() -> endpoint
                    else -> "$endpoint · $origin"
                }
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val lastSeenMs = device.lastSeenMs
            if (lastSeenMs == null) {
                TextButton(
                    onClick = onForget,
                    modifier = Modifier.semantics { contentDescription = "Forget ${device.name}" },
                ) {
                    Text("Forget")
                }
            } else {
                FreshnessBadge(lastSeenMs = lastSeenMs, nowProvider = nowProvider)
            }
        }
    }
}

@Composable
private fun FreshnessBadge(lastSeenMs: Long, nowProvider: () -> Long) {
    val isFading by remember(lastSeenMs, nowProvider) {
        derivedStateOf { nowProvider() - lastSeenMs >= SIGNAL_FADING_MS }
    }
    if (isFading) {
        StatusPill("Signal fading", Tone.Warn)
    } else {
        StatusPill("Live", Tone.Good)
    }
}

@Composable
private fun ManualAddCard(onAdd: (String) -> Boolean, modifier: Modifier = Modifier) {
    var text by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf(false) }
    val submit = { error = !onAdd(text) }
    SectionCard(modifier) {
        Text("Add by IP", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(
            "For networks that block broadcasts. Find the address in your router or the camera's serial log.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it
                error = false
            },
            label = { Text("IP address, e.g. 192.168.1.40") },
            singleLine = true,
            isError = error,
            supportingText = if (error) {
                { Text(IP_ERROR_TEXT) }
            } else {
                null
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Go,
            ),
            keyboardActions = KeyboardActions(onGo = { submit() }),
            shape = MaterialTheme.shapes.large,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { if (error) error(IP_ERROR_TEXT) },
        )
        GradientButton("Connect", onClick = submit, enabled = text.isNotBlank(), modifier = Modifier.fillMaxWidth())
    }
}

@Preview(name = "Discover Light", showBackground = true)
@Composable
private fun DiscoverContentLightPreview() {
    DiscoverPreviewBody(darkTheme = false)
}

@Preview(name = "Discover Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun DiscoverContentDarkPreview() {
    DiscoverPreviewBody(darkTheme = true)
}

@Composable
private fun DiscoverPreviewBody(darkTheme: Boolean) {
    val previewNow = 10_000L
    val uiState = remember {
        DiscoverUiState(
            devices = listOf(
                FoundDevice(
                    key = "a1b2c30de5f6",
                    name = "camx-studio",
                    host = "192.168.1.40",
                    port = DEFAULT_HTTP_PORT,
                    firmware = "camx-mini-1.3.0",
                    lastSeenMs = 9_500L,
                ),
                FoundDevice(
                    key = "b2c3d41ef607",
                    name = "camx-b-cam",
                    host = "192.168.1.41",
                    port = DEFAULT_HTTP_PORT,
                    firmware = "camx-mini-1.3.0",
                    lastSeenMs = 6_000L,
                ),
                FoundDevice(
                    key = "ip:192.168.1.50:8080",
                    name = "192.168.1.50",
                    host = "192.168.1.50",
                    port = 8080,
                    firmware = "",
                    lastSeenMs = null,
                ),
            ),
        )
    }
    CamxTheme(darkTheme = darkTheme) {
        DiscoverContent(
            uiState = uiState,
            nowProvider = { previewNow },
            snackbarHostState = remember { SnackbarHostState() },
            onConnect = {},
            onForget = {},
            onAddManual = { true },
        )
    }
}
