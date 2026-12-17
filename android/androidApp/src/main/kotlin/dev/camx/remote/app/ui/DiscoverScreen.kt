package dev.camx.remote.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.camx.remote.discovery.parseManualAddress

private val MAX_CONTENT_WIDTH = 680.dp
private val ItemWidthModifier = Modifier
    .widthIn(max = MAX_CONTENT_WIDTH)
    .fillMaxWidth()

private const val IP_ERROR_TEXT = "Enter an IPv4 address, optionally with :port"

private const val ITEM_HEADER = "header"
private const val ITEM_SEARCHING = "searching"
private const val ITEM_DEVICE = "device"
private const val ITEM_DISCOVERY_ERROR = "discovery_error"
private const val ITEM_LOCAL_NETWORK_SETTINGS = "local_network_settings"
private const val ITEM_MANUAL_ADD = "manual_add"

@Immutable
internal sealed interface DiscoverAction {
    data object StartDiscovery : DiscoverAction
    data object StopDiscovery : DiscoverAction
    data class Connect(val deviceKey: String) : DiscoverAction
    data class Forget(val deviceKey: String) : DiscoverAction
    data class AddManual(val host: String, val port: Int) : DiscoverAction
}

@Composable
internal fun DiscoverScreen(
    uiState: DiscoverUiState,
    snackbarHostState: SnackbarHostState?,
    onAction: (DiscoverAction) -> Unit,
    isActive: Boolean = true,
) {
    val latestOnAction by rememberUpdatedState(onAction)

    // Key on isActive so returning mid-crossfade (while still composed) restarts UDP discovery.
    LifecycleStartEffect(isActive) {
        if (isActive) {
            latestOnAction(DiscoverAction.StartDiscovery)
        }
        onStopOrDispose {
            if (isActive) {
                latestOnAction(DiscoverAction.StopDiscovery)
            }
        }
    }

    DiscoverContent(
        uiState = uiState,
        snackbarHostState = snackbarHostState,
        onAction = onAction,
    )
}

@Composable
internal fun DiscoverContent(
    uiState: DiscoverUiState,
    snackbarHostState: SnackbarHostState?,
    onAction: (DiscoverAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val devices = uiState.devices
    val discoveryError = uiState.discoveryError
    val beaconCount = remember(devices) { devices.count { !it.isManual } }
    val layoutDirection = LocalLayoutDirection.current
    val contentInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets.displayCutout)
    val onConnect = remember(onAction) { { key: String -> onAction(DiscoverAction.Connect(key)) } }
    val onForget = remember(onAction) { { key: String -> onAction(DiscoverAction.Forget(key)) } }
    val onAddManual = remember(onAction) {
        { host: String, port: Int -> onAction(DiscoverAction.AddManual(host, port)) }
    }

    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = contentInsets,
        snackbarHost = {
            snackbarHostState?.let { hostState ->
                SnackbarHost(
                    hostState = hostState,
                    modifier = Modifier
                        .consumeWindowInsets(contentInsets)
                        .imePadding(),
                )
            }
        },
    ) { padding ->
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
                Column(ItemWidthModifier.padding(horizontal = 4.dp)) {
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
                    copy = searchingHeaderCopy(
                        count = beaconCount,
                        isSearching = discoveryError == null,
                        localNetworkBlocked = uiState.localNetworkBlocked,
                    ),
                    isSearching = discoveryError == null,
                    modifier = ItemWidthModifier,
                )
            }
            items(
                items = devices,
                key = { "$ITEM_DEVICE:${it.key}" },
                contentType = { ITEM_DEVICE },
            ) { device ->
                DeviceCard(
                    device = device,
                    onConnect = onConnect,
                    onForget = onForget,
                    modifier = ItemWidthModifier.animateItem(),
                )
            }
            discoveryError?.let { error ->
                item(key = ITEM_DISCOVERY_ERROR, contentType = ITEM_DISCOVERY_ERROR) {
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = ItemWidthModifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }
            }
            if (uiState.localNetworkBlocked) {
                item(key = ITEM_LOCAL_NETWORK_SETTINGS, contentType = ITEM_LOCAL_NETWORK_SETTINGS) {
                    val context = LocalContext.current
                    Row(ItemWidthModifier) {
                        TextButton(onClick = context::openAppDetailsSettings) { Text("Open settings") }
                    }
                }
            }
            item(key = ITEM_MANUAL_ADD, contentType = ITEM_MANUAL_ADD) {
                ManualAddCard(onAdd = onAddManual, modifier = ItemWidthModifier)
            }
        }
    }
}

@Immutable
internal data class SearchingHeaderCopy(val status: String, val subtitle: String)

internal fun searchingHeaderCopy(count: Int, isSearching: Boolean, localNetworkBlocked: Boolean): SearchingHeaderCopy =
    when {
        // Adding by IP cannot help either: without the permission no LAN request gets through.
        localNetworkBlocked -> SearchingHeaderCopy(
            status = "Local network access off",
            subtitle = "Cameras on this Wi-Fi can't be found or controlled until it is allowed.",
        )
        !isSearching -> SearchingHeaderCopy(
            status = "Discovery paused",
            subtitle = "Broadcast discovery unavailable. Add the camera by IP below.",
        )
        else -> SearchingHeaderCopy(
            status = when (count) {
                0 -> "Searching for cameras…"
                1 -> "1 camera found"
                else -> "$count cameras found"
            },
            subtitle = "Listening for beacons. Phone and camera must share a network.",
        )
    }

/** Opens this app's system settings page, where Nearby devices (local network) access is granted. */
private fun Context.openAppDetailsSettings() {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No settings activity on this device profile; the message above still tells the user what to allow.
    }
}

@Composable
private fun SearchingHeader(
    copy: SearchingHeaderCopy,
    isSearching: Boolean,
    modifier: Modifier = Modifier,
) {
    SectionCard(modifier.animateContentSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (isSearching) {
                SearchingPulse(accent = MaterialTheme.colorScheme.primary)
            } else {
                StaticRadarIcon(accent = MaterialTheme.colorScheme.outline)
            }
            Spacer(Modifier.width(18.dp))
            Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                Text(copy.status, style = MaterialTheme.typography.titleLarge)
                Text(
                    copy.subtitle,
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
    device: DiscoverDeviceItem,
    onConnect: (String) -> Unit,
    onForget: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val largeFont = LocalDensity.current.fontScale >= LARGE_FONT_SCALE_THRESHOLD
    Surface(
        onClick = { onConnect(device.key) },
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        tonalElevation = 1.dp,
    ) {
        if (largeFont) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceLensBadge()
                    Spacer(Modifier.width(16.dp))
                    DeviceMetadata(device = device, maxNameLines = 2, modifier = Modifier.weight(1f))
                }
                DeviceCardTrailing(device = device, onForget = onForget)
            }
        } else {
            Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                DeviceLensBadge()
                Spacer(Modifier.width(16.dp))
                DeviceMetadata(device = device, maxNameLines = 1, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(12.dp))
                DeviceCardTrailing(device = device, onForget = onForget)
            }
        }
    }
}

@Composable
private fun DeviceLensBadge() {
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
}

@Composable
private fun DeviceMetadata(
    device: DiscoverDeviceItem,
    maxNameLines: Int,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Text(
            text = device.name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = maxNameLines,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = device.detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DeviceCardTrailing(
    device: DiscoverDeviceItem,
    onForget: (String) -> Unit,
) {
    if (device.isManual) {
        TextButton(
            onClick = { onForget(device.key) },
            modifier = Modifier.semantics { contentDescription = "Forget ${device.name}" },
        ) {
            Text("Forget", modifier = Modifier.clearAndSetSemantics {})
        }
    } else if (device.isFading) {
        StatusPill("Signal fading", Tone.Warn)
    } else {
        StatusPill("Live", Tone.Good)
    }
}

@Composable
private fun ManualAddCard(
    onAdd: (host: String, port: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf(false) }
    val submit = {
        val parsed = parseManualAddress(text)
        if (parsed == null) {
            error = true
        } else {
            error = false
            onAdd(parsed.first, parsed.second)
        }
    }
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
                {
                    Text(
                        text = IP_ERROR_TEXT,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }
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
    val uiState = remember {
        DiscoverUiState(
            devices = listOf(
                DiscoverDeviceItem(
                    key = "a1b2c30de5f6",
                    name = "camx-studio",
                    detail = "192.168.1.40 · camx-mini-1.3.0",
                    isManual = false,
                    isFading = false,
                ),
                DiscoverDeviceItem(
                    key = "b2c3d41ef607",
                    name = "camx-b-cam",
                    detail = "192.168.1.41 · camx-mini-1.3.0",
                    isManual = false,
                    isFading = true,
                ),
                DiscoverDeviceItem(
                    key = "ip:192.168.1.50:8080",
                    name = "192.168.1.50",
                    detail = "192.168.1.50:8080 · saved, added by IP",
                    isManual = true,
                    isFading = false,
                ),
            ),
        )
    }
    CamxTheme(darkTheme = darkTheme) {
        DiscoverContent(
            uiState = uiState,
            snackbarHostState = remember { SnackbarHostState() },
            onAction = {},
        )
    }
}
