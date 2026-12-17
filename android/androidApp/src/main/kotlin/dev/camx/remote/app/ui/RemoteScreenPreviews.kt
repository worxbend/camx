package dev.camx.remote.app.ui

import android.content.res.Configuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import dev.camx.remote.discovery.DEFAULT_HTTP_PORT
import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.Preset
import dev.camx.remote.session.Link
import dev.camx.remote.session.SessionState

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
            onAction = {},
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

// Previews draw no system bars: 320 dp is a 360 dp landscape phone minus its status and gesture bars.
@Preview(name = "Remote Wide Landscape Timing Fault", showBackground = true, widthDp = 780, heightDp = 320)
@Preview(
    name = "Remote Wide Landscape Timing Fault Large Font",
    showBackground = true,
    widthDp = 780,
    heightDp = 320,
    fontScale = 1.3f,
)
@Composable
private fun RemoteWideLandscapeTimingFaultPreview() {
    // Smallest common landscape pad: the full three-line recovery hint must stay readable.
    RemotePreviewHost(
        darkTheme = false,
        sessionState = SessionState(
            link = Link.Online,
            owned = false,
            device = previewDeviceState(armed = true, referenced = false, stopped = true, fault = "timing_fault"),
        ),
    )
}

@Preview(name = "Remote Tall Wide Tablet", showBackground = true, widthDp = 840, heightDp = 760)
@Composable
private fun RemoteTallWideTabletPreview() {
    RemotePreviewHost(
        darkTheme = true,
        sessionState = SessionState(
            link = Link.Online,
            owned = true,
            device = previewDeviceState(armed = true, referenced = true),
        ),
    )
}

@Preview(name = "Remote Large Font", showBackground = true, fontScale = 1.5f)
@Composable
private fun RemoteLargeFontPreview() {
    RemotePreviewHost(
        darkTheme = false,
        sessionState = SessionState(
            link = Link.Online,
            owned = true,
            device = previewDeviceState(armed = true, referenced = true),
        ),
    )
}
