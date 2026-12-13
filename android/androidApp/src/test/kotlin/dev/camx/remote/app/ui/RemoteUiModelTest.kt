package dev.camx.remote.app.ui

import dev.camx.remote.discovery.FoundDevice
import dev.camx.remote.protocol.Axis
import dev.camx.remote.protocol.DeviceState
import dev.camx.remote.protocol.MotionScales
import dev.camx.remote.protocol.Preset
import dev.camx.remote.session.Link
import dev.camx.remote.session.SessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteUiModelTest {
    private val sampleDevice = FoundDevice(
        key = "a1b2c30de5f6",
        name = "camx-studio",
        host = "192.168.1.40",
        port = 80,
        firmware = "camx-mini-1.3.0",
        lastSeenMs = 1_000L,
    )

    private fun deviceState(
        apiMinor: Int = 1,
        armed: Boolean = false,
        referenced: Boolean = false,
        stopped: Boolean = false,
        moving: Boolean = false,
        jogging: Boolean = false,
        fault: String = "ok",
        storageOk: Boolean = true,
        settingsDirty: Boolean = false,
        eta: Double = 0.0,
        speedScale: Double = 1.0,
        panSpeed: Double = 60.0,
        tiltSpeed: Double = 40.0,
        presets: List<Preset> = emptyList(),
    ): DeviceState = DeviceState(
        apiMinor = apiMinor,
        epoch = 10L,
        seq = 1L,
        armed = armed,
        referenced = referenced,
        stopped = stopped,
        moving = moving,
        jogging = jogging,
        fault = fault,
        storageOk = storageOk,
        settingsDirty = settingsDirty,
        eta = eta,
        motion = MotionScales(speed = speedScale),
        axes = listOf(
            Axis(degrees = 15.0, minimum = -170.0, maximum = 170.0, speed = panSpeed),
            Axis(degrees = -5.0, minimum = -30.0, maximum = 50.0, speed = tiltSpeed),
        ),
        presets = presets,
    )

    @Test
    fun connectingAndUnauthorizedStatesDisableControlsAndReportHints() {
        val connecting = toRemoteUiModel(sampleDevice, SessionState(link = Link.Connecting))
        assertEquals("camx-studio", connecting.topBar.title)
        assertEquals("192.168.1.40 · Connecting", connecting.topBar.subtitle)
        assertTrue(connecting.topBar.showProgress)
        assertFalse(connecting.showUnauthorizedBanner)
        assertFalse(connecting.canJog)
        assertEquals("Connecting…", connecting.jogHint)
        assertTrue(connecting.statusRow.isEmpty)
        assertNull(connecting.readout.panDegrees)
        assertEquals(UNKNOWN_READOUT, connecting.readout.panReadout)

        val unauthorized = toRemoteUiModel(sampleDevice, SessionState(link = Link.Unauthorized))
        assertTrue(unauthorized.showUnauthorizedBanner)
        assertEquals("192.168.1.40 · Token refused", unauthorized.topBar.subtitle)
        assertEquals("Enter the API token to connect", unauthorized.jogHint)

        val offline = toRemoteUiModel(sampleDevice, SessionState(link = Link.Offline, device = deviceState(armed = true, referenced = true)))
        assertEquals("192.168.1.40 · Offline", offline.topBar.subtitle)
        assertEquals("Camera offline", offline.jogHint)
        assertFalse(offline.canJog)
        assertFalse(offline.canArm)
        assertFalse(offline.canDisarm)
    }

    @Test
    fun onlineOwnedArmedV11EnablesJogCenterDisarmAndPresetSave() {
        val state = deviceState(
            apiMinor = 1,
            armed = true,
            referenced = true,
            speedScale = 0.5,
        )
        val model = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = state, owned = true),
        )

        assertTrue(model.canJog)
        assertEquals("", model.jogHint)
        assertFalse(model.canArm)
        assertTrue(model.canDisarm)
        assertFalse(model.canReference)
        assertTrue(model.canCenter)
        assertTrue(model.canSavePreset)
        assertTrue(model.supportsV11)
        assertTrue(model.controls.canAdjustSpeed)
        assertEquals("50 %", model.controls.speedPercentLabel)
        assertEquals("Full pad: pan 30.0°/s · tilt 20.0°/s", model.controls.fullPadSpeedSummary)
        assertEquals("+15.0°", model.readout.panReadout)
        assertEquals("\u22125.0°", model.readout.tiltReadout)
    }

    @Test
    fun firmwareV10DisablesV11SpeedAndPresetSave() {
        val state = deviceState(apiMinor = 0, armed = false, referenced = true)
        val model = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = state, owned = false),
        )

        assertFalse(model.supportsV11)
        assertFalse(model.controls.supportsV11)
        assertFalse(model.controls.canAdjustSpeed)
        assertFalse(model.canSavePreset)
        assertFalse(model.presets.supportsV11)
        assertEquals("Tap to recall", model.presets.subtitle)
        assertTrue(model.canArm)
        assertTrue(model.canReference)
    }

    @Test
    fun stoppedTimingFaultAndStatusBadgesAreExhaustivelyMapped() {
        val timingFaultState = deviceState(
            armed = false,
            referenced = false,
            stopped = true,
            fault = "timing_fault",
            storageOk = false,
            settingsDirty = true,
        )
        val model = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = timingFaultState, owned = false),
        )

        assertFalse(model.canJog)
        assertTrue(model.jogHint.startsWith("Timing fault: position lost."))
        assertEquals(
            listOf(
                StatusBadge("Released", Tone.Neutral),
                StatusBadge("No reference", Tone.Warn),
                StatusBadge("STOP latched", Tone.Bad),
                StatusBadge("Fault: timing fault", Tone.Bad),
                StatusBadge("Storage error", Tone.Bad),
                StatusBadge("Unsaved until release", Tone.Warn),
            ),
            model.statusRow.badges,
        )

        val movingState = deviceState(armed = true, referenced = true, moving = true, eta = 2.34)
        val movingModel = toRemoteUiModel(
            sampleDevice,
            SessionState(link = Link.Online, device = movingState, owned = true),
        )
        assertTrue(movingModel.statusRow.badges.contains(StatusBadge("Moving · 2.3 s", Tone.Good)))
        assertFalse(movingModel.canCenter)
        assertFalse(movingModel.canSavePreset)
    }

    @Test
    fun presetsUiStateDefensivelyCopiesInputList() {
        val mutable = mutableListOf(Preset(valid = true, pan = 10.0, tilt = 5.0, name = "Desk"))
        val uiState = PresetsUiState(mutable)
        mutable.clear()
        assertEquals(1, uiState.items.size)
        assertEquals("Desk", uiState.items[0].name)
    }

    @Test
    fun computeDialFractionsHandlesDegenerateAndNonFiniteRangesSafely() {
        val normal = computeDialFractions(degrees = 0.0, min = -170.0, max = 170.0)
        assertEquals(0.5f, normal.current)
        assertEquals(0.5f, normal.zero)

        val unknownTilt = computeDialFractions(degrees = null, min = -30.0, max = 50.0)
        assertEquals(0.375f, unknownTilt.zero)
        assertEquals(0.375f, unknownTilt.current)

        val positiveRange = computeDialFractions(degrees = null, min = 10.0, max = 50.0)
        assertEquals(0f, positiveRange.zero)
        assertEquals(0f, positiveRange.current)

        val equalBounds = computeDialFractions(degrees = 10.0, min = 10.0, max = 10.0)
        assertEquals(0.5f, equalBounds.current)
        assertEquals(0.5f, equalBounds.zero)

        val invertedBounds = computeDialFractions(degrees = 0.0, min = 50.0, max = -30.0)
        assertEquals(0.5f, invertedBounds.current)
        assertEquals(0.5f, invertedBounds.zero)

        val nonFinite = computeDialFractions(degrees = Double.NaN, min = -170.0, max = 170.0)
        assertEquals(0.5f, nonFinite.current)
        assertEquals(0.5f, nonFinite.zero)
    }
}
